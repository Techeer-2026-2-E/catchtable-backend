package com.catchtable.reservation.service;

import com.catchtable.payment.PaymentTestData;
import com.catchtable.store.service.BusinessHourService;
import com.catchtable.waiting.WaitingBusinessHourFixture;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;

// 캐시 가능한 하루 값은 수량과 첫 선점 만료 시각을 같은 스냅샷에서 읽어야 한다.
@SpringBootTest
class AvailabilitySnapshotTest {
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2030-01-20T09:00:00+09:00");

    @TestConfiguration
    static class TimeConfig {
        @Bean @Primary Clock testClock() {
            return Clock.fixed(NOW.toInstant(), ZoneId.of("Asia/Seoul"));
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired ReservationAvailabilityService availability;
    @SpyBean BusinessHourService hours;

    @Test
    void holdExpiryCommittedMidComputationDoesNotSplitCountsFromExpiry() {
        var data = new PaymentTestData(jdbc);
        Long owner = data.member("OWNER");
        Long customer = data.member("CUSTOMER");
        Long store = data.store(owner);
        try {
            WaitingBusinessHourFixture.saveAllDays(jdbc, store, LocalTime.of(13, 0), LocalTime.of(22, 0));
            Long hold = data.hold(customer, store, 0); // 18:00 on the same day, the store's only table
            jdbc.update("UPDATE reservation SET requested_at = ?, hold_expires_at = ? WHERE id = ?",
                    NOW.minusMinutes(5), NOW.plusSeconds(1), hold);
            var once = new AtomicBoolean();
            // After the computation has started, another transaction commits the hold's expiry.
            doAnswer(call -> {
                if (once.compareAndSet(false, true)) {
                    CompletableFuture.runAsync(() -> jdbc.update("UPDATE reservation SET status = 'EXPIRED' WHERE id = ?", hold)).join();
                }
                return call.callRealMethod();
            }).when(hours).getOpeningWindows(eq(store), any());

            var day = availability.cacheableDay(store, NOW.toLocalDate(), 2, NOW.toInstant());

            var sixPm = day.response().slots().stream().filter(s -> s.reservationStartAt().getHour() == 18).findFirst().orElseThrow();
            assertThat(sixPm.availableTableCount()).isZero();
            assertThat(day.expiresAt()).isEqualTo(NOW.plusSeconds(1).toInstant());
        } finally {
            WaitingBusinessHourFixture.clear(jdbc, store);
            data.deleteStore(store, List.of(owner, customer));
        }
    }
}
