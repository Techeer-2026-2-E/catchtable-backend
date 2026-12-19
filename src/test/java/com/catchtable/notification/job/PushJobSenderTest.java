package com.catchtable.notification.job;

import com.catchtable.notification.client.WebPushGateway;
import com.catchtable.notification.client.WebPushGateway.Outcome;
import com.catchtable.notification.client.WebPushGateway.Subscription;
import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationMessage;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.entity.PushSubscription;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PushJobSenderTest {

    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-02T03:00:00Z"), ZoneId.of("Asia/Seoul"));
    private static final OffsetDateTime NOW = OffsetDateTime.now(CLOCK);
    private static final Long MEMBER = 7L;

    private final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final NotificationJobSender checks = mock(NotificationJobSender.class);
    private final PushSubscriptionRepository subscriptions = mock(PushSubscriptionRepository.class);
    private final WebPushGateway gateway = mock(WebPushGateway.class);
    private final PushJobSender sender = new PushJobSender(checks, subscriptions, gateway, mapper, CLOCK, mock(NotificationStages.class));
    private final AtomicInteger claimChecks = new AtomicInteger();
    private final Runnable checkClaim = claimChecks::incrementAndGet;

    @BeforeEach
    void setUp() {
        when(checks.allowsSetting(any())).thenReturn(true);
    }

    @Test
    @DisplayName("알림 설정이 꺼져 있으면 보내지 않는다")
    void settingDisabledSkipsGateway() throws Exception {
        when(checks.allowsSetting(any())).thenReturn(false);

        assertThat(sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isEqualTo(NotificationJobResult.SETTING_DISABLED);
        verify(gateway, never()).send(any(), any(), any(), any());
    }

    @Test
    @DisplayName("지난 호출이면 보내지 않는다")
    void staleCallSkipsGateway() throws Exception {
        when(checks.activeCallExpiresAt(any())).thenReturn(Optional.empty());

        assertThat(sender.send(job(NotificationType.WAITING_CALLED), checkClaim))
                .isEqualTo(NotificationJobResult.STALE_CALL);
        verify(gateway, never()).send(any(), any(), any(), any());
    }

    @Test
    @DisplayName("구독이 없으면 NO_SUBSCRIPTION이다")
    void noSubscription() throws Exception {
        subscriptions();

        assertThat(sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isEqualTo(NotificationJobResult.NO_SUBSCRIPTION);
    }

    @Test
    @DisplayName("한 곳이라도 성공하면 SENT이고 재시도하지 않는다")
    void oneSentWins() throws Exception {
        subscriptions("a", "b");
        answers(Outcome.RETRY, Outcome.SENT);

        assertThat(sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isEqualTo(NotificationJobResult.SENT);
    }

    @Test
    @DisplayName("성공 0이고 재시도 대상이 있으면 작업을 재시도한다")
    void retryWithoutSuccessThrows() throws Exception {
        subscriptions("a", "b");
        answers(Outcome.RETRY, Outcome.REJECTED);

        assertThatThrownBy(() -> sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isInstanceOf(NotificationJobSender.DeliveryRetry.class);
    }

    @Test
    @DisplayName("404·410 구독은 지우고, 남은 구독이 없으면 NO_SUBSCRIPTION이다")
    void goneDeletesAndEndsNoSubscription() throws Exception {
        subscriptions("a");
        answers(Outcome.GONE);

        assertThat(sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isEqualTo(NotificationJobResult.NO_SUBSCRIPTION);
        verify(subscriptions).deleteByEndpoint(endpoint("a"));
    }

    @Test
    @DisplayName("거절만 남으면 PUSH_REJECTED이다")
    void rejectedOnly() throws Exception {
        subscriptions("a", "b", "c");
        answers(Outcome.REJECTED, Outcome.VAPID_REJECTED, Outcome.GONE);

        assertThat(sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim))
                .isEqualTo(NotificationJobResult.PUSH_REJECTED);
    }

    @Test
    @DisplayName("구독마다 보내기 전에 처리권을 확인한다")
    void checksClaimBeforeEachSubscription() throws Exception {
        subscriptions("a", "b");
        answers(Outcome.REJECTED, Outcome.SENT);

        sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim);

        assertThat(claimChecks.get()).isEqualTo(2);
    }

    @Test
    @DisplayName("호출 알림 TTL은 호출 만료까지 남은 시간이다")
    void callTtlUntilExpiry() throws Exception {
        when(checks.activeCallExpiresAt(any())).thenReturn(Optional.of(NOW.plusSeconds(90)));

        assertThat(sentTtl(job(NotificationType.WAITING_CALLED))).isEqualTo(Duration.ofSeconds(90));
    }

    @Test
    @DisplayName("호출 만료가 1초도 안 남았어도 TTL은 최소 1초다")
    void callTtlAtLeastOneSecond() throws Exception {
        when(checks.activeCallExpiresAt(any())).thenReturn(Optional.of(NOW.plusNanos(300_000_000)));

        assertThat(sentTtl(job(NotificationType.WAITING_CALLED))).isEqualTo(Duration.ofSeconds(1));
    }

    @Test
    @DisplayName("호출이 아닌 알림 TTL은 1일이다")
    void otherTtlOneDay() throws Exception {
        assertThat(sentTtl(job(NotificationType.RESERVATION_CHANGED))).isEqualTo(Duration.ofDays(1));
    }

    @Test
    @DisplayName("본문에 제목·메시지·종류·대상·tag(eventId)를 담고, Topic은 eventId의 하이픈을 뺀 값이다")
    void bodyCarriesTagFromEventId() throws Exception {
        when(checks.activeCallExpiresAt(any())).thenReturn(Optional.of(NOW.plusSeconds(60)));
        NotificationJob job = job(NotificationType.WAITING_CALLED);
        String eventId = mapper.readTree(job.getPayload()).get("eventId").asText();
        subscriptions("a");
        answers(Outcome.SENT);

        sender.send(job, checkClaim);

        var body = ArgumentCaptor.forClass(byte[].class);
        var topic = ArgumentCaptor.forClass(String.class);
        verify(gateway).send(any(), body.capture(), any(), topic.capture());
        JsonNode json = mapper.readTree(new String(body.getValue(), StandardCharsets.UTF_8));
        assertThat(json.get("title").asText()).isEqualTo("웨이팅 호출");
        assertThat(json.get("body").asText()).isEqualTo("알림 본문");
        assertThat(json.get("type").asText()).isEqualTo("WAITING_CALLED");
        assertThat(json.get("targetId").asLong()).isEqualTo(10L);
        assertThat(json.get("tag").asText()).isEqualTo(eventId);
        assertThat(topic.getValue()).isEqualTo(eventId.replace("-", "")).hasSize(32);
    }

    @Test
    @DisplayName("재전송(N2)을 켜면 본문에 eventId와 memberId를 더한다 (끄면 기존 본문 그대로)")
    void bodyCarriesEventIdAndMemberWhenReplayIsOn() throws Exception {
        assertThat(sentBody(false).has("eventId")).isFalse();
        JsonNode on = sentBody(true);
        assertThat(on.get("eventId").asText()).isEqualTo(on.get("tag").asText());
        assertThat(on.get("memberId").asLong()).isEqualTo(MEMBER);
    }

    private JsonNode sentBody(boolean replay) throws Exception {
        when(checks.replayEnabled()).thenReturn(replay);
        org.mockito.Mockito.clearInvocations(gateway);
        subscriptions("a");
        answers(Outcome.SENT);
        sender.send(job(NotificationType.RESERVATION_CHANGED), checkClaim);
        var body = ArgumentCaptor.forClass(byte[].class);
        verify(gateway).send(any(), body.capture(), any(), any());
        return mapper.readTree(new String(body.getValue(), StandardCharsets.UTF_8));
    }

    private Duration sentTtl(NotificationJob job) {
        subscriptions("a");
        answers(Outcome.SENT);
        sender.send(job, checkClaim);
        var ttl = ArgumentCaptor.forClass(Duration.class);
        verify(gateway).send(any(), any(), ttl.capture(), anyString());
        return ttl.getValue();
    }

    private void subscriptions(String... names) {
        List<PushSubscription> rows = Arrays.stream(names).map(name -> {
            PushSubscription row = mock(PushSubscription.class);
            when(row.getEndpoint()).thenReturn(endpoint(name));
            when(row.getP256dh()).thenReturn("p256dh-" + name);
            when(row.getAuth()).thenReturn("auth-" + name);
            return row;
        }).toList();
        when(subscriptions.findAllByMemberId(MEMBER)).thenReturn(rows);
    }

    // 구독 순서대로 응답을 정한다
    private void answers(Outcome... outcomes) {
        for (int i = 0; i < outcomes.length; i++) {
            String name = String.valueOf((char) ('a' + i));
            when(gateway.send(eq(new Subscription(endpoint(name), "p256dh-" + name, "auth-" + name)),
                    any(), any(), any())).thenReturn(outcomes[i]);
        }
    }

    private static String endpoint(String name) {
        return "https://fcm.googleapis.com/fcm/send/" + name;
    }

    // recorder가 저장하는 것과 같은 방식으로 job을 만든다
    private NotificationJob job(NotificationType type) throws Exception {
        var event = new CustomerNotificationEvent(MEMBER, type, 10L, "알림 본문");
        String payload = mapper.writeValueAsString(NotificationMessage.from(event, LocalDateTime.now(CLOCK)));
        return NotificationJob.push("test:" + type + ":PUSH", MEMBER, type, 10L,
                type == NotificationType.WAITING_CALLED ? 1 : null, payload, NOW);
    }
}
