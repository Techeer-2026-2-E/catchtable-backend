package com.catchtable.notification.service;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.job.NotificationJobRecorder;
import com.catchtable.notification.job.NotificationStages;
import com.catchtable.notification.repository.AlimtalkOutboxRepository;
import com.catchtable.notification.repository.NotificationRepository;
import com.catchtable.waiting.repository.WaitingRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.OffsetDateTime;

@Service
@RequiredArgsConstructor
public class AlimtalkOutboxRecorder {
    private final AlimtalkOutboxRepository outbox;
    private final WaitingRepository waitings;
    private final NotificationSettingService settings;
    private final Clock clock;
    private final NotificationRepository inbox;
    private final NotificationStages stages;
    @Value("${alimtalk.mode:simulation}")
    private String mode;

    @Transactional(propagation = Propagation.MANDATORY)
    public void record(CustomerNotificationEvent event) {
        if (!settings.allows(event.memberId(), event.type())) return;
        var waiting = waitings.findById(event.targetId()).orElseThrow();
        if (!waiting.getMember().getId().equals(event.memberId())) {
            throw new IllegalArgumentException("Waiting notification member mismatch");
        }
        Long notificationId = stages.enabled()
                ? inbox.findIdByMemberIdAndEventKey(event.memberId(), NotificationJobRecorder.inboxKeyOf(event)).orElse(null)
                : null;
        if (notificationId == null) {
            outbox.enqueue(waiting, OffsetDateTime.now(clock), mode);
        } else {
            // N3: 호출 알림톡은 마지막 단계. 웹 푸시(없으면 SSE) 결과가 기록될 때 실행 시각이 정해지고, 확인되면 취소된다
            outbox.enqueue(waiting, OffsetDateTime.now(clock), mode, notificationId, NotificationStages.HELD);
        }
    }
}
