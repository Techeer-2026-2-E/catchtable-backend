package com.catchtable.notification.job;

import com.catchtable.notification.client.WebPushGateway;
import com.catchtable.notification.client.WebPushGateway.Outcome;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.entity.PushSubscription;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

// PUSH 작업 1개를 회원의 모든 구독(브라우저)에 보낸다. TX 밖에서 실행된다
@Slf4j
@Component
@RequiredArgsConstructor
public class PushJobSender {

    static final Duration DEFAULT_TTL = Duration.ofDays(1);
    private static final Duration MIN_TTL = Duration.ofSeconds(1);
    private static final Map<NotificationType, String> TITLES = Map.of(
            NotificationType.WAITING_CALLED, "웨이팅 호출",
            NotificationType.WAITING_CANCELED, "웨이팅 취소",
            NotificationType.WAITING_EXPIRED, "웨이팅 만료",
            NotificationType.WAITING_REGISTERED, "웨이팅 번호 발급",
            NotificationType.RESERVATION_CHANGED, "예약 변경",
            NotificationType.RESERVATION_CANCELED, "예약 취소");

    private final NotificationJobSender checks;
    private final PushSubscriptionRepository subscriptions;
    private final WebPushGateway gateway;
    private final ObjectMapper objectMapper;
    private final Clock clock;
    private final NotificationStages stages;

    // 성공 1곳 이상 → SENT, 성공 0·재시도 대상 있음 → DeliveryRetry, 남은 구독 없음 → NO_SUBSCRIPTION, 그 밖 → PUSH_REJECTED
    public NotificationJobResult send(NotificationJob job, Runnable checkClaim) {
        if (stages.enabled() && stages.isAcked(job)) {
            return NotificationJobResult.ACKED; // 보류 중 확인이 왔거나, 가져간 뒤 확인이 왔다
        }
        if (!checks.allowsSetting(job)) {
            return NotificationJobResult.SETTING_DISABLED;
        }
        Duration ttl = DEFAULT_TTL;
        if (job.getEventType() == NotificationType.WAITING_CALLED) {
            // 늦게 도착한 호출은 의미가 없으므로 호출 만료 시각까지만 보관하게 한다
            Optional<OffsetDateTime> expiresAt = checks.activeCallExpiresAt(job);
            if (expiresAt.isEmpty()) {
                return NotificationJobResult.STALE_CALL;
            }
            Duration left = Duration.between(OffsetDateTime.now(clock), expiresAt.get());
            ttl = left.compareTo(MIN_TTL) < 0 ? MIN_TTL : left.withNanos(0);
        }

        List<PushSubscription> targets = subscriptions.findAllByMemberId(job.getMemberId());
        if (targets.isEmpty()) {
            return NotificationJobResult.NO_SUBSCRIPTION;
        }
        JsonNode stored = read(job.getPayload());
        String eventId = stored.get("eventId").asText();
        byte[] body = bodyOf(job, stored, eventId);
        String topic = eventId.replace("-", "");  // 푸시 서비스가 같은 알림의 대기 중인 이전 전송을 바꾼다

        int sent = 0;
        int retry = 0;
        int rejected = 0;
        for (PushSubscription subscription : targets) {
            checkClaim.run();
            Outcome outcome = gateway.send(new WebPushGateway.Subscription(
                    subscription.getEndpoint(), subscription.getP256dh(), subscription.getAuth()), body, ttl, topic);
            switch (outcome) {
                case SENT -> sent++;
                case GONE -> subscriptions.deleteByEndpoint(subscription.getEndpoint());
                case RETRY -> retry++;
                case REJECTED, VAPID_REJECTED -> rejected++;
            }
        }

        if (sent > 0) {
            if (retry + rejected > 0) {
                log.warn("웹 푸시 일부 실패 jobId={}, sent={}, retry={}, rejected={}", job.getId(), sent, retry, rejected);
            }
            return NotificationJobResult.SENT;
        }
        if (retry > 0) {
            throw new NotificationJobSender.DeliveryRetry("웹 푸시 성공 0, 재시도 대상 있음 jobId=" + job.getId());
        }
        return rejected == 0 ? NotificationJobResult.NO_SUBSCRIPTION : NotificationJobResult.PUSH_REJECTED;
    }

    // 브라우저(sw.js)가 받는 본문. 이동 화면은 type·targetId로 프런트가 정한다. tag로 같은 알림을 바꿔 보여 준다
    private byte[] bodyOf(NotificationJob job, JsonNode stored, String eventId) {
        var body = new java.util.LinkedHashMap<String, Object>();
        body.put("title", TITLES.getOrDefault(job.getEventType(), "알림"));
        body.put("body", stored.path("message").asText(""));
        body.put("type", job.getEventType().name());
        body.put("targetId", job.getTargetId());
        body.put("tag", eventId);
        if (stages.enabled()) {
            body.put("staged", true); // N3 서버의 푸시는 SSE로 확인되지 않았을 때만 나가므로 서비스 워커가 항상 띄운다
        }
        if (checks.replayEnabled()) {
            // N2: 서비스 워커가 수신 확인(N3)에 쓴다. 서비스 워커는 페이지의 로그인 상태를 읽을 수 없다
            body.put("eventId", eventId);
            body.put("memberId", job.getMemberId());
        }
        try {
            return objectMapper.writeValueAsBytes(body);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("웹 푸시 본문 변환 실패", e);
        }
    }

    private JsonNode read(String payload) {
        try {
            return objectMapper.readTree(payload);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("저장된 알림 본문을 읽을 수 없음", e);
        }
    }
}
