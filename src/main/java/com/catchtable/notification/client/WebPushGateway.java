package com.catchtable.notification.client;

import java.net.URI;
import java.time.Duration;

// 구독 1개에 웹 푸시 1건 전송. 결과를 보고 무엇을 할지는 호출부가 정한다
public interface WebPushGateway {

    Outcome send(Subscription subscription, byte[] body, Duration ttl, String topic);

    // 브라우저 PushSubscription 값 (base64url 키)
    record Subscription(String endpoint, String p256dh, String auth) {
        // endpoint 경로와 키는 비밀에 가까우므로 호스트만 보인다
        @Override
        public String toString() {
            String host;
            try {
                host = URI.create(endpoint).getHost();
            } catch (IllegalArgumentException e) {
                host = "invalid";
            }
            return "Subscription[host=" + host + "]";
        }
    }

    enum Outcome {
        SENT,           // 2xx
        GONE,           // 404·410, 구독 삭제
        RETRY,          // 429·5xx·연결 실패·타임아웃
        REJECTED,       // 400·413 등, 그 구독만 실패
        VAPID_REJECTED  // 403, VAPID 설정 문제
    }
}
