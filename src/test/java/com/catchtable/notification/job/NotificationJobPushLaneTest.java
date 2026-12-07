package com.catchtable.notification.job;

import com.catchtable.notification.client.WebPushGateway;
import com.catchtable.notification.client.WebPushGateway.Outcome;
import com.catchtable.notification.client.WebPushTestKeys;
import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

// 실제 PostgreSQL에서 PUSH 전용 스레드가 작업을 가져가 결과를 남기는지 확인한다
@SpringBootTest
class NotificationJobPushLaneTest {

    private static final WebPushTestKeys VAPID = WebPushTestKeys.generate();
    private static final WebPushTestKeys BROWSER = WebPushTestKeys.generate();

    @DynamicPropertySource
    static void vapidKeys(DynamicPropertyRegistry registry) {
        registry.add("webpush.public-key", VAPID::publicBase64);
        registry.add("webpush.private-key", VAPID::privateBase64);
    }

    @MockBean WebPushGateway gateway;
    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired PushSubscriptionRepository subscriptions;
    @Autowired NotificationJobWorker worker;
    @Autowired JdbcTemplate jdbc;

    private Long memberId;

    @BeforeEach
    void setUp() {
        memberId = jdbc.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES ('고객', '010-0000-0000', 'CUSTOMER')
                RETURNING id""", Long.class);
        subscriptions.upsert(memberId, "https://fcm.googleapis.com/fcm/send/lane-" + memberId,
                BROWSER.publicBase64(), "auth", OffsetDateTime.now());
    }

    // 알림함·알림 작업·구독은 회원 FK CASCADE로 같이 삭제
    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM member WHERE id = ?", memberId);
    }

    @Test
    @DisplayName("커밋되면 PUSH 스레드가 보내고 SENT로 끝내며, NOTIFY는 따로 끝난다")
    void pushIsSentAfterCommit() {
        when(gateway.send(any(), any(), any(), any())).thenReturn(Outcome.SENT);

        publish(1L);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            assertThat(job("PUSH", 1L)).containsEntry("status", "DONE").containsEntry("result", "SENT");
            assertThat(job("NOTIFY", 1L)).containsEntry("status", "DONE").containsEntry("result", "NO_CONNECTION");
        });
    }

    @Test
    @DisplayName("같은 회원의 앞선 PUSH가 재시도 중이어도 다음 PUSH는 먼저 끝난다")
    void retryingPushDoesNotBlockNextPush() {
        when(gateway.send(any(), any(), any(), any())).thenAnswer(call -> {
            String body = new String(call.<byte[]>getArgument(1), StandardCharsets.UTF_8);
            return body.contains("\"targetId\":1,") ? Outcome.RETRY : Outcome.SENT;
        });

        publish(1L);
        publish(2L);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(job("PUSH", 2L)).containsEntry("status", "DONE").containsEntry("result", "SENT"));
        assertThat(job("PUSH", 1L).get("status")).isIn("PENDING", "PROCESSING");
    }

    @Test
    @DisplayName("구독이 없으면 NO_SUBSCRIPTION으로 끝난다")
    void noSubscriptionEndsJob() {
        jdbc.update("DELETE FROM push_subscription WHERE member_id = ?", memberId);

        publish(1L);

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(job("PUSH", 1L)).containsEntry("status", "DONE").containsEntry("result", "NO_SUBSCRIPTION"));
    }

    private void publish(Long targetId) {
        transactionTemplate.executeWithoutResult(status -> publisher.publishEvent(
                new CustomerNotificationEvent(memberId, NotificationType.WAITING_EXPIRED, targetId, "만료")));
    }

    private Map<String, Object> job(String kind, Long targetId) {
        worker.wake(com.catchtable.notification.entity.NotificationJobKind.valueOf(kind));
        return jdbc.queryForMap("""
                SELECT status, result FROM notification_job
                WHERE member_id = ? AND kind = ? AND target_id = ?""", memberId, kind, targetId);
    }
}
