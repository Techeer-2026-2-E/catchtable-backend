package com.catchtable.notification.dto;

// 꺼져 있으면 publicKey는 null. 프런트는 enabled가 false면 구독하지 않는다
public record VapidKeyResponse(boolean enabled, String publicKey) {

    public static VapidKeyResponse disabled() {
        return new VapidKeyResponse(false, null);
    }
}
