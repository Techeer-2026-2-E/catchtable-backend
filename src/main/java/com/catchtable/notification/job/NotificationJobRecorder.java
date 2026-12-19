package com.catchtable.notification.job;

import com.catchtable.notification.config.WebPushProperties;
import com.catchtable.notification.dto.CustomerNotificationBatch;
import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationMessage;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.Notification;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.repository.NotificationBatchRepository;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.waiting.dto.WaitingQueueChangedEvent;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import com.catchtable.notification.repository.NotificationRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;

// 알림 전송 작업 저장 (아웃박스). 업무 TX 안에서 같이 저장하고, 커밋되면 전송 스레드를 깨운다.
@Slf4j
@Component
@RequiredArgsConstructor
public class NotificationJobRecorder {

    private final NotificationJobRepository jobRepository;
    private final NotificationBatchRepository batchRepository;
    private final NotificationJobWorker worker;
    private final ObjectMapper objectMapper;
    private final WebPushProperties webPushProperties;
    private final NotificationCluster cluster;
    private final Clock clock;
    private final NotificationRepository inbox;
    private final NotificationStages stages;

    // N2: 고객 알림의 eventId를 알림함 행 id로 (재연결 때 Last-Event-ID 뒤의 알림을 알림함에서 다시 보낸다)
    @Value("${notification.replay.enabled:false}")
    private boolean replayEnabled;

    // 고객 알림 6종 → NOTIFY (푸시 대상이면 PUSH도), 점주 목록 갱신 → REFRESH
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(CustomerNotificationEvent event) {
        requireWritableTransaction();
        OffsetDateTime now = OffsetDateTime.now(clock);

        if (Notification.isInboxType(event.type())) {
            String jobKey = jobKeyOf(event);
            Integer callCount = callCountOf(event);
            String payload = payloadOf(event);  // 한 번만 만들어 NOTIFY·PUSH가 같은 eventId를 쓴다
            int saved = jobRepository.insertNotifyIfAbsent(
                    jobKey, event.memberId(), event.type().name(), event.targetId(), callCount, payload, now);
            wakeAfterCommit(saved, NotificationJobKind.NOTIFY);
            // 탭을 닫아도 알아야 할 알림은 웹 푸시도 보낸다 (SSE는 그대로)
            if (isPushTarget(event) && webPushProperties.isEnabled()) {
                if (stages.enabled()) {
                    // N3: SSE 결과가 기록될 때까지 보류. 그때 바로(연결 없음) 또는 3초 뒤(확인 대기)로 정해진다
                    // 호출은 SSE(NOTIFY 레인)가 밀려도 생성 + 3초에는 푸시 단계로 간다 (검토 M4)
                    OffsetDateTime notBefore = event.type() == NotificationType.WAITING_CALLED
                            ? now.plus(NotificationStages.SSE_ACK_WINDOW) : NotificationStages.HELD;
                    int held = jobRepository.insertHeldPushIfAbsent(jobKey + ":PUSH", event.memberId(), event.type().name(),
                            event.targetId(), callCount, payload, now, notBefore);
                    if (held > 0 && notBefore != NotificationStages.HELD) stages.wakePushAfterCommit(notBefore);
                } else {
                    int pushSaved = jobRepository.insertPushIfAbsent(
                            jobKey + ":PUSH", event.memberId(), event.type().name(), event.targetId(), callCount, payload, now);
                    wakeAfterCommit(pushSaved, NotificationJobKind.PUSH);
                }
            }
            return;
        }
        if (event.type() == NotificationType.WAITING_CHANGED) {
            // WAITING_CHANGED의 targetId는 매장 id
            int saved = jobRepository.coalesceRefresh(event.targetId(), now);
            wakeAfterCommit(saved, NotificationJobKind.REFRESH);
        }
        // WAITING_POSITION_CHANGED는 업무 코드가 직접 발행하지 않음 (QUEUE 작업이 보낼 때 만듦)
    }

    // 고객 알림 여러 건 → 알림함·NOTIFY·PUSH를 각각 한 문장으로. 건별 record와 같은 키·본문·설정 규칙.
    // 알림함을 먼저 저장하고 RETURNING으로 받은 id를 N2 eventId로 쓴다. 이미 있던 행(돌려받지 못함)은 건별 경로처럼 조회한다.
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(CustomerNotificationBatch batch) {
        requireWritableTransaction();
        if (batch.events().isEmpty()) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now(clock);
        var inbox = batch.events().stream().map(e -> new NotificationBatchRepository.Inbox(
                e.memberId(), e.targetId(), e.type().name(), e.message(), inboxKeyOf(e))).toList();
        var inboxIds = batchRepository.insertInbox(inbox, now);
        var notify = new ArrayList<NotificationBatchRepository.Job>();
        var push = new ArrayList<NotificationBatchRepository.Job>();
        for (var event : batch.events()) {
            Long inboxId = inboxIds.get(inboxKeyOf(event));
            String payload = inboxId != null ? payloadOf(event, inboxId) : payloadOf(event);
            var job = new NotificationBatchRepository.Job(jobKeyOf(event), event.memberId(), event.type().name(),
                    event.targetId(), callCountOf(event), payload);
            notify.add(job);
            if (isPushTarget(event) && webPushProperties.isEnabled()) {
                push.add(new NotificationBatchRepository.Job(job.jobKey() + ":PUSH", job.memberId(), job.eventType(),
                        job.targetId(), job.callCount(), job.payload()));
            }
        }
        wakeAfterCommit(batchRepository.insertJobs("NOTIFY", notify, now), NotificationJobKind.NOTIFY);
        if (!push.isEmpty() && stages.enabled()) {
            batchRepository.insertJobs("PUSH", push, now, NotificationStages.HELD); // N3: SSE 결과가 기록될 때까지 보류
        } else if (!push.isEmpty()) {
            wakeAfterCommit(batchRepository.insertJobs("PUSH", push, now), NotificationJobKind.PUSH);
        }
    }

    // 대기열 변경 → QUEUE
    @EventListener
    @Transactional(propagation = Propagation.MANDATORY)
    public void record(WaitingQueueChangedEvent event) {
        requireWritableTransaction();
        int saved = jobRepository.coalesceQueue(
                event.storeId(), event.waitingDate(), OffsetDateTime.now(clock));
        wakeAfterCommit(saved, NotificationJobKind.QUEUE);
    }

    // 점주·시스템이 바꾼 알림만 푸시. 예약 취소는 점주 취소 또는 늦게 확정된 취소만
    private static boolean isPushTarget(CustomerNotificationEvent event) {
        return switch (event.type()) {
            case WAITING_CALLED, WAITING_CANCELED, WAITING_EXPIRED, WAITING_REGISTERED, RESERVATION_CHANGED -> true;
            case RESERVATION_CANCELED -> event.pushCancel();
            default -> false;
        };
    }

    // 업무 이벤트 키(없으면 발행 키) + 알림 종류 + 수신자. 알림함 event_key에 수신자를 붙인 것
    public static String jobKeyOf(CustomerNotificationEvent event) {
        return inboxKeyOf(event) + ":" + event.memberId();
    }

    // NotificationInboxRecorder의 event_key와 같은 규칙
    public static String inboxKeyOf(CustomerNotificationEvent event) {
        String base = (event.waitingEvent() != null)
                ? event.waitingEvent().eventKey()
                : event.deliveryKey();
        return base + ":" + event.type();
    }

    // 호출 알림만 몇 번째 호출인지 남김 (보낼 때 지난 호출 거르기)
    private Integer callCountOf(CustomerNotificationEvent event) {
        if (event.type() != NotificationType.WAITING_CALLED || event.waitingEvent() == null) {
            return null;
        }
        return event.waitingEvent().callCount();
    }

    // SSE 본문을 지금 만들어 둠. eventId도 여기서 한 번 정해져서 다시 보내도 같음
    private String payloadOf(CustomerNotificationEvent event) {
        Long inboxId = null;
        if (replayEnabled) {
            // 알림함 저장(NotificationInboxRecorder, 먼저 실행)과 같은 TX라 행이 보인다
            inboxId = inbox.findIdByMemberIdAndEventKey(event.memberId(), inboxKeyOf(event)).orElse(null);
            if (inboxId == null) {
                log.warn("알림함 행이 없어 UUID eventId 사용 memberId={}, type={}", event.memberId(), event.type());
            }
        }
        return payloadOf(event, inboxId);
    }

    // 고객 알림 작업(NOTIFY·PUSH) 본문 JSON. N2를 켜고 알림함 id를 주면 eventId = 알림함 id(10진수 문자열),
    // 아니면 UUID. 알림함을 묶음으로 저장하는 경로도 저장한 id를 넘겨 같은 본문을 만든다
    public String payloadOf(CustomerNotificationEvent event, Long inboxId) {
        NotificationMessage message = NotificationMessage.from(event, LocalDateTime.now(clock));
        if (replayEnabled && inboxId != null) {
            message = message.withEventId(String.valueOf(inboxId));
        }
        try {
            return objectMapper.writeValueAsString(message);
        } catch (JsonProcessingException e) {
            throw new IllegalArgumentException("알림 본문 변환 실패: type=" + event.type(), e);
        }
    }

    // 새 작업 또는 갱신을 합친 작업이 커밋되면 해당 워커를 깨운다.
    private void wakeAfterCommit(int saved, NotificationJobKind kind) {
        if (saved == 0) {
            return;
        }
        if (kind != NotificationJobKind.PUSH) {
            cluster.signal(kind); // 수신자 연결이 다른 앱에 있으면 그 앱이 깨어나 가져간다 (꺼져 있으면 아무것도 안 함)
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                worker.wake(kind);
            }
        });
    }

    private void requireWritableTransaction() {
        if (TransactionSynchronizationManager.isCurrentTransactionReadOnly()) {
            throw new IllegalStateException("알림 작업은 쓰기 가능한 업무 TX에서만 저장");
        }
    }
}
