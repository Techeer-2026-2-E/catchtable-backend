package com.catchtable.waiting.service;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.store.entity.Store;
import com.catchtable.waiting.dto.WaitingQueueChangedEvent;
import com.catchtable.waiting.entity.Waiting;
import com.catchtable.waiting.dto.WaitingEventSnapshot;
import com.catchtable.waiting.dto.WaitingEventReference;
import com.catchtable.waiting.entity.WaitingEndHistory;
import com.catchtable.waiting.repository.WaitingEndHistoryRepository;
import com.catchtable.waiting.repository.WaitingRepository;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.function.Predicate;

// 호출 후 응답·입장 기한 자동 만료, 지난 접수일의 호출 전 대기 정리
@Slf4j
@Component
@RequiredArgsConstructor
public class WaitingExpiryScheduler {

    private final WaitingRepository waitingRepository;
    private final WaitingEventRecorder eventRecorder;
    private final WaitingEndHistoryRepository historyRepository;
    private final ApplicationEventPublisher eventPublisher;
    private final TransactionTemplate transactions;
    private final Clock clock;

    // 자정을 넘겨 영업하는 매장의 진행 중 손님을 끝내지 않도록 새벽 고정 시각
    static final String UNATTENDED_CRON = "0 0 6 * * *";

    // 만료 건수 반환
    @Scheduled(initialDelayString = "${waiting.expiry-interval-ms:60000}",
            fixedDelayString = "${waiting.expiry-interval-ms:60000}")
    public int expireCalledWaitings() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        return eachInTransaction(waitingRepository.findCallExpiredIds(now), "웨이팅 자동 만료",
                waitingId -> expire(waitingId, now));
    }

    // 지난 접수일의 호출 전 대기 정리 건수 반환. 알림·대기열 이벤트는 보내지 않는다.
    @Scheduled(cron = "${waiting.unattended-expiry-cron:" + UNATTENDED_CRON + "}", zone = "Asia/Seoul")
    public int expireUnattendedWaitings() {
        OffsetDateTime now = OffsetDateTime.now(clock);
        LocalDate today = LocalDate.now(clock);
        return eachInTransaction(waitingRepository.findUnattendedIds(today), "웨이팅 미호출 정리",
                waitingId -> expireUnattended(waitingId, today, now));
    }

    private int eachInTransaction(List<Long> waitingIds, String task, Predicate<Long> work) {
        int done = 0;
        for (Long waitingId : waitingIds) {
            // 건별 트랜잭션
            try {
                if (Boolean.TRUE.equals(transactions.execute(transaction -> work.test(waitingId)))) {
                    done++;
                }
            } catch (RuntimeException exception) {
                log.warn("{} 실패 waitingId={}", task, waitingId, exception);
            }
        }
        return done;
    }

    private boolean expireUnattended(Long waitingId, LocalDate today, OffsetDateTime now) {
        Waiting waiting = waitingRepository.findByIdForUpdate(waitingId).orElse(null);
        var before = waiting == null ? null : WaitingEventSnapshot.of(waiting);
        // 잠금 후 상태·접수일 재확인
        WaitingEndHistory history = waiting == null ? null : waiting.expireUnattended(today, now);
        if (history == null) {
            return false;
        }
        historyRepository.save(history);
        eventRecorder.ended(history, before);
        return true;
    }

    private boolean expire(Long waitingId, OffsetDateTime now) {
        Waiting waiting = waitingRepository.findByIdForUpdate(waitingId).orElse(null);
        var before = waiting == null ? null : WaitingEventSnapshot.of(waiting);
        // 잠금 후 상태·기한 재확인
        WaitingEndHistory history = waiting == null ? null : waiting.expire(now);
        if (history == null) {
            return false;
        }
        historyRepository.save(history);
        var event = eventRecorder.ended(history, before);
        Store store = waiting.getStore();
        eventPublisher.publishEvent(new CustomerNotificationEvent(
                waiting.getMember().getId(), NotificationType.WAITING_EXPIRED, waiting.getId(),
                "호출 후 응답·입장 기한이 지나 웨이팅이 종료되었습니다.").withWaitingEvent(event));
        eventPublisher.publishEvent(new CustomerNotificationEvent(
                store.getOwner().getId(), NotificationType.WAITING_CHANGED, store.getId(),
                "대기 목록이 변경되었습니다.").withWaitingEvent(event));
        eventPublisher.publishEvent(new WaitingQueueChangedEvent(store.getId(), waiting.getWaitingDate()).withWaitingEvent(event));
        return true;
    }
}
