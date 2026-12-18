package com.catchtable.waiting.dto;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationPayload;
import com.catchtable.notification.dto.NotificationType;

import java.time.LocalDate;
import java.util.UUID;

// 대기표(202)로 받은 번호 발급 알림 본문. 대기표 화면은 receiptId로 자기 알림인지 판단한다(contracts/waiting.md).
public record WaitingRegisteredPayload(String status, UUID receiptId, long waitingId, int waitNumber,
                                       long storeId, String storeName, LocalDate waitingDate) implements NotificationPayload {

    public static CustomerNotificationEvent event(long memberId, UUID receiptId, long waitingId, int waitNumber,
                                                  long storeId, String storeName, LocalDate waitingDate) {
        String message = "%s 웨이팅 %d번이 발급되었습니다.".formatted(storeName, waitNumber);
        // 대기표는 한 번만 발급되므로 대기표 id로 키를 고정한다(재시도·재조회에도 같은 알림)
        return new CustomerNotificationEvent(memberId, NotificationType.WAITING_REGISTERED, waitingId, message,
                new WaitingRegisteredPayload("REGISTERED", receiptId, waitingId, waitNumber, storeId, storeName, waitingDate),
                null, "waiting-receipt:" + receiptId, false);
    }
}
