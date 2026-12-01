package com.catchtable.waiting.entity;

public enum WaitingEndReason {
    OWNER_CANCELED,
    CUSTOMER_CANCELED,
    NO_RESPONSE,
    NO_SHOW,
    AUTO_EXPIRED,
    UNATTENDED_EXPIRED, // 호출 없이 접수일이 지나 06:00에 일괄 정리
    LEGACY_EXPIRED
}
