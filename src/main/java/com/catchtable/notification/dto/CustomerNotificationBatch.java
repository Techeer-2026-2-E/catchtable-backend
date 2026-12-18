package com.catchtable.notification.dto;

import com.catchtable.notification.entity.Notification;

import java.util.List;

/**
 * 한 업무 TX에서 생긴 고객 알림 여러 건. 알림함·NOTIFY·PUSH를 각각 한 문장으로 저장한다(건별 이벤트와 같은 키·본문).
 * 알림톡 대상(호출)은 건별 이벤트로만 보낸다.
 */
public record CustomerNotificationBatch(List<CustomerNotificationEvent> events) {
    public CustomerNotificationBatch {
        events = List.copyOf(events);
        for (var event : events) {
            if (!Notification.isInboxType(event.type()) || event.type() == NotificationType.WAITING_CALLED) {
                throw new IllegalArgumentException("묶음 저장 대상이 아닌 알림: " + event.type());
            }
        }
    }
}
