package com.catchtable.notification.client;

import com.catchtable.notification.config.WebPushProperties;
import com.google.crypto.tink.apps.webpush.WebPushHybridEncrypt;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.regex.Pattern;

// 웹 푸시 전송: 본문 암호화(RFC 8291, Tink) + VAPID 서명(RFC 8292) + HTTP POST(RFC 8030)
@Slf4j
public class VapidWebPushGateway implements WebPushGateway {

    // Topic 헤더 규칙: base64url 문자 32자 이하
    private static final Pattern TOPIC = Pattern.compile("[A-Za-z0-9_-]{1,32}");

    private final HttpClient httpClient;
    private final Duration requestTimeout;
    private final VapidSigner signer;

    public VapidWebPushGateway(WebPushProperties properties, Clock clock,
                               Duration connectTimeout, Duration requestTimeout) {
        this.signer = new VapidSigner(properties.getPublicKey(), properties.getPrivateKey(),
                properties.getSubject(), clock);
        this.httpClient = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        this.requestTimeout = requestTimeout;
    }

    @Override
    public Outcome send(Subscription subscription, byte[] body, Duration ttl, String topic) {
        URI endpoint;
        byte[] encrypted;
        try {
            endpoint = URI.create(subscription.endpoint());
            encrypted = new WebPushHybridEncrypt.Builder()
                    .withAuthSecret(Base64.getUrlDecoder().decode(subscription.auth()))
                    .withRecipientPublicKey(Base64.getUrlDecoder().decode(subscription.p256dh()))
                    .build()
                    .encrypt(body, null);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            // 구독 값이 잘못됐거나 본문이 너무 큼. 다시 보내도 같으므로 그 구독만 실패
            log.warn("웹 푸시 암호화 실패 {}: {}", subscription, e.getClass().getSimpleName());
            return Outcome.REJECTED;
        }

        var request = HttpRequest.newBuilder(endpoint)
                .timeout(requestTimeout)
                .header("TTL", String.valueOf(Math.max(0, ttl.toSeconds())))
                .header("Content-Encoding", "aes128gcm")
                .header("Content-Type", "application/octet-stream")
                .header("Authorization", signer.authorization(endpoint))
                .POST(HttpRequest.BodyPublishers.ofByteArray(encrypted));
        if (topic != null && TOPIC.matcher(topic).matches()) {
            request.header("Topic", topic);
        }

        try {
            int status = httpClient.send(request.build(), HttpResponse.BodyHandlers.discarding()).statusCode();
            Outcome outcome = outcomeOf(status);
            if (outcome == Outcome.VAPID_REJECTED) {
                log.error("웹 푸시 VAPID 거절 {} status={} (키·subject 설정 확인)", subscription, status);
            } else if (outcome != Outcome.SENT) {
                log.info("웹 푸시 응답 {} status={} outcome={}", subscription, status, outcome);
            }
            return outcome;
        } catch (IOException e) {
            // 연결 실패·타임아웃(HttpTimeoutException 포함)
            log.info("웹 푸시 전송 실패 {}: {}", subscription, e.getClass().getSimpleName());
            return Outcome.RETRY;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.RETRY;
        }
    }

    static Outcome outcomeOf(int status) {
        if (status >= 200 && status < 300) {
            return Outcome.SENT;
        }
        if (status == 404 || status == 410) {
            return Outcome.GONE;
        }
        if (status == 429 || status >= 500) {
            return Outcome.RETRY;
        }
        if (status == 403) {
            return Outcome.VAPID_REJECTED;
        }
        return Outcome.REJECTED;
    }
}
