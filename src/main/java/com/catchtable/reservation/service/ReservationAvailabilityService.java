package com.catchtable.reservation.service;

import com.catchtable.reservation.dto.AvailabilityResponse;
import com.catchtable.reservation.dto.AvailableTableCountResponse;
import com.catchtable.store.dto.OpeningWindow;
import com.catchtable.store.entity.Store;
import com.catchtable.store.repository.StoreRepository;
import com.catchtable.store.repository.StoreTableRepository;
import com.catchtable.store.service.BusinessHourService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.server.ResponseStatusException;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class ReservationAvailabilityService {

    private static final ZoneId STORE_ZONE = ZoneId.of("Asia/Seoul");

    private final StoreRepository storeRepository;
    private final StoreTableRepository storeTableRepository;
    private final BusinessHourService businessHourService;
    private final Clock clock;

    public AvailabilityResponse getAvailability(Long storeId, LocalDate date, int partySize) {
        validatePartySize(partySize);
        Store store = findStore(storeId);
        return calculate(store,date,partySize,OffsetDateTime.now(clock));
    }

    public record CacheableDay(AvailabilityResponse response, Instant expiresAt) {}

    // 수량과 첫 선점 만료 시각을 같은 스냅샷에서 읽는다. 사이에 선점 만료가 커밋되면 만료 경계를 넘긴 값을 캐시할 수 있다.
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    public CacheableDay cacheableDay(Long storeId, LocalDate date, int partySize, Instant startedAt) {
        validatePartySize(partySize);
        Store store=findStore(storeId);
        OffsetDateTime at=OffsetDateTime.now(clock);
        AvailabilityResponse response=calculate(store,date,partySize,at);
        Instant expires=startedAt.plusSeconds(2);
        Instant midnight=at.atZoneSameInstant(STORE_ZONE).toLocalDate().plusDays(1).atStartOfDay(STORE_ZONE).toInstant();
        if(midnight.isBefore(expires)) expires=midnight;
        for(var slot:response.slots()) {
            Instant cutoff=slot.reservationStartAt().minusMinutes(store.getBookingDeadlineMinutes()).toInstant();
            if(cutoff.isBefore(expires)) expires=cutoff;
        }
        if(!response.slots().isEmpty()) {
            var expiry=storeTableRepository.firstHoldExpiry(storeId,at);
            if(expiry.isPresent() && expiry.get().isBefore(expires)) expires=expiry.get();
        }
        return new CacheableDay(response,expires);
    }

    private AvailabilityResponse calculate(Store store,LocalDate date,int partySize,OffsetDateTime nowAt) {
        Long storeId=store.getId();
        LocalDateTime now = nowAt.atZoneSameInstant(STORE_ZONE).toLocalDateTime();
        // 오늘부터 bookingOpenDays일 뒤까지 포함한다. 범위 밖은 빈 목록이 아니라 잘못된 요청이다.
        if (date.isBefore(now.toLocalDate()) || date.isAfter(now.toLocalDate().plusDays(store.getBookingOpenDays()))) {
            throw badRequest("예약 가능한 날짜 범위를 벗어났습니다.");
        }

        LocalDateTime dayStart = date.atStartOfDay();
        LocalDateTime dayEnd = date.plusDays(1).atStartOfDay();
        List<OffsetDateTime> candidates = new ArrayList<>();
        // 전날 밤 영업이 자정을 넘긴 경우 조회 날짜의 새벽 슬롯도 포함한다.
        List<OpeningWindow> windows = new ArrayList<>(businessHourService.getOpeningWindows(storeId, date.minusDays(1)));
        windows.addAll(businessHourService.getOpeningWindows(storeId, date));

        for (OpeningWindow window : windows) {
            // 시작은 조회 날짜 안에 두되, 이용 종료까지 같은 영업 구간에 있어야 한다.
            LocalDateTime first = roundUpToSlot(max(window.start(), dayStart), store.getReservationSlotMinutes());
            LocalDateTime last = min(window.end(), dayEnd);
            for (LocalDateTime start = first;
                 start.isBefore(last) && !start.plusMinutes(store.getReservationDurationMinutes()).isAfter(window.end());
                 start = start.plusMinutes(store.getReservationSlotMinutes())) {
                if (start.isBefore(now.plusMinutes(store.getBookingDeadlineMinutes()))) {
                    continue;
                }
                OffsetDateTime startAt = start.atZone(STORE_ZONE).toOffsetDateTime();
                candidates.add(startAt);
            }
        }
        List<OffsetDateTime> starts = candidates.stream().distinct().sorted().toList();
        List<Long> counts = storeTableRepository.countAvailableBySlots(storeId, partySize, starts,
                store.getReservationDurationMinutes(), nowAt);
        List<AvailabilityResponse.Slot> ordered = IntStream.range(0, starts.size())
                .mapToObj(i -> new AvailabilityResponse.Slot(starts.get(i), counts.get(i), counts.get(i) > 0))
                .toList();
        return new AvailabilityResponse(storeId, date, partySize, ordered);
    }

    public AvailableTableCountResponse getAvailableTableCount(Long storeId, OffsetDateTime startAt, int partySize) {
        validatePartySize(partySize);
        Store store = findStore(storeId);
        OffsetDateTime now = OffsetDateTime.now(clock);
        validateBookable(store, startAt, now);
        long count = storeTableRepository.countAvailable(storeId, partySize, startAt,
                startAt.plusMinutes(store.getReservationDurationMinutes()), now);
        return new AvailableTableCountResponse(storeId, startAt, partySize, count);
    }

    // 단건 가용 수량 조회와 예약 생성에 같은 시간·영업 규칙을 적용한다.
    public void validateBookable(Store store, OffsetDateTime startAt, OffsetDateTime now) {
        store.validateManaged();
        if (!startAt.isAfter(now)) {
            throw badRequest("예약 시작 시각은 현재 시각 이후여야 합니다.");
        }
        LocalDateTime localStart = startAt.atZoneSameInstant(STORE_ZONE).toLocalDateTime();
        LocalDateTime localNow = now.atZoneSameInstant(STORE_ZONE).toLocalDateTime();
        int minuteOfDay = localStart.getHour() * 60 + localStart.getMinute();
        if (localStart.getSecond() != 0 || localStart.getNano() != 0
                || minuteOfDay % store.getReservationSlotMinutes() != 0) {
            throw badRequest("예약 시작 시각이 매장의 예약 시간 간격과 맞지 않습니다.");
        }
        store.validateBookable(localStart, localNow);
        if (!businessHourService.isOpenBetween(store.getId(), localStart,
                localStart.plusMinutes(store.getReservationDurationMinutes()))) {
            throw badRequest("예약 시간이 매장 영업시간을 벗어났습니다.");
        }
    }

    private Store findStore(Long storeId) {
        Store store = storeRepository.findById(storeId)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "매장을 찾을 수 없습니다."));
        store.validateManaged();
        return store;
    }

    private static void validatePartySize(int partySize) {
        if (partySize <= 0) {
            throw badRequest("예약 인원은 1명 이상이어야 합니다.");
        }
    }

    // 슬롯 경계로 올림한다. 30분 간격에서 10:00:01은 10:30으로 넘어간다.
    private static LocalDateTime roundUpToSlot(LocalDateTime time, int slotMinutes) {
        LocalDateTime midnight = time.toLocalDate().atStartOfDay();
        long minutes = Duration.between(midnight, time).toMinutes();
        long rounded = ((minutes + slotMinutes - 1) / slotMinutes) * slotMinutes;
        LocalDateTime candidate = midnight.plusMinutes(rounded);
        return candidate.isBefore(time) ? candidate.plusMinutes(slotMinutes) : candidate;
    }

    private static LocalDateTime max(LocalDateTime first, LocalDateTime second) {
        return first.isAfter(second) ? first : second;
    }

    private static LocalDateTime min(LocalDateTime first, LocalDateTime second) {
        return first.isBefore(second) ? first : second;
    }

    private static ResponseStatusException badRequest(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }
}
