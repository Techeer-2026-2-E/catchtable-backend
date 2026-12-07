package com.catchtable.notification.dto;

import com.catchtable.waiting.dto.WaitingEventReference;

public record CustomerNotificationEvent(
         Long memberId,
        NotificationType type,
        Long targetId,      // 예약/웨이팅 id, WAITING_CHANGED는 매장 id
        String message,
        NotificationPayload payload,   // 부가 데이터가 없는 알림은 null
        WaitingEventReference waitingEvent, // internal correlation; NotificationMessage does not expose this
        String deliveryKey,
        boolean pushCancel  // RESERVATION_CANCELED만 사용: 점주 취소 또는 환불이 늦게 끝나 확정된 취소면 웹 푸시
) {

    public CustomerNotificationEvent withWaitingEvent(WaitingEventReference reference) {
        return new CustomerNotificationEvent(memberId, type, targetId, message, payload, reference, deliveryKey, pushCancel);
    }

    public CustomerNotificationEvent(Long memberId, NotificationType type, Long targetId,
                                     String message, NotificationPayload payload, WaitingEventReference reference) {
        this(memberId, type, targetId, message, payload, reference, java.util.UUID.randomUUID().toString(), false);
    }

    public CustomerNotificationEvent(Long memberId, NotificationType type, Long targetId,
                                     String message, NotificationPayload payload) {
        this(memberId, type, targetId, message, payload, null);
    }

    public CustomerNotificationEvent(Long memberId, NotificationType type, Long targetId,
                                     String message)
    {
        this(memberId,type,targetId,message,null);
    }

    // 예약 취소 알림 (푸시 여부를 호출부가 정함)
    public CustomerNotificationEvent(Long memberId, NotificationType type, Long targetId,
                                     String message, boolean pushCancel) {
        this(memberId, type, targetId, message, null, null, java.util.UUID.randomUUID().toString(), pushCancel);
    }
}
