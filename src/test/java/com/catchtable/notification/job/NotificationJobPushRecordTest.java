package com.catchtable.notification.job;

import com.catchtable.notification.client.WebPushTestKeys;
import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

// VAPID 키가 있는 설정에서 푸시 대상 알림이 NOTIFY와 함께 PUSH 작업으로 저장되는지 확인한다
@SpringBootTest
class NotificationJobPushRecordTest {

    private static final WebPushTestKeys VAPID = WebPushTestKeys.generate();

    @DynamicPropertySource
    static void vapidKeys(DynamicPropertyRegistry registry) {
        registry.add("webpush.public-key", VAPID::publicBase64);
        registry.add("webpush.private-key", VAPID::privateBase64);
    }

    @Autowired ApplicationEventPublisher publisher;
    @Autowired TransactionTemplate transactionTemplate;
    @Autowired JdbcTemplate jdbc;
    @Autowired com.catchtable.notification.service.NotificationInboxService inbox;

    private Long memberId;

    @BeforeEach
    void setUp() {
        memberId = jdbc.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES ('고객', '010-0000-0000', 'CUSTOMER')
                RETURNING id""", Long.class);
    }

    // 알림함·알림 작업은 회원 FK CASCADE로 같이 삭제
    @AfterEach
    void tearDown() {
        jdbc.update("DELETE FROM member WHERE id = ?", memberId);
    }

    @ParameterizedTest
    @EnumSource(value = NotificationType.class,
            names = {"WAITING_CALLED", "WAITING_CANCELED", "WAITING_EXPIRED", "RESERVATION_CHANGED"})
    @DisplayName("푸시 대상 알림은 NOTIFY와 같은 값으로 PUSH도 저장한다")
    void pushTargetSavesNotifyAndPush(NotificationType type) {
        publish(new CustomerNotificationEvent(memberId, type, 10L, "알림"));

        Map<String, Object> notify = job("NOTIFY");
        Map<String, Object> push = job("PUSH");
        assertThat(push.get("job_key")).isEqualTo(notify.get("job_key") + ":PUSH");
        assertThat(push.get("event_type")).isEqualTo(type.name());
        assertThat(push.get("target_id")).isEqualTo(notify.get("target_id"));
        assertThat(push.get("payload")).isEqualTo(notify.get("payload"));  // 같은 eventId
    }

    @Test
    @DisplayName("단계적 전달(N3)을 끄면 PUSH는 바로 실행 대상이고, 수신 확인은 기록만 하고 푸시를 취소하지 않는다")
    void stagedOffKeepsConcurrentPush() {
        publish(new CustomerNotificationEvent(memberId, NotificationType.WAITING_EXPIRED, 10L, "만료"));
        assertThat(jdbc.queryForObject("SELECT not_before FROM notification_job WHERE kind = 'PUSH' AND member_id = ?",
                java.time.OffsetDateTime.class, memberId)).isNull();
        Long notificationId = jdbc.queryForObject("SELECT id FROM notification WHERE member_id = ?", Long.class, memberId);
        // 전송 스레드가 끝낸 뒤 보내기 전 상태로 되돌려, 확인이 대기 중인 푸시를 취소하지 않는지 본다
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5)).until(() -> "DONE".equals(pushStatus()));
        jdbc.update("""
                UPDATE notification_job SET status = 'PENDING', result = NULL, finished_at = NULL
                WHERE kind = 'PUSH' AND member_id = ?""", memberId);

        inbox.ack(memberId, notificationId, com.catchtable.notification.job.NotificationStages.Channel.SSE);

        assertThat(pushStatus()).isEqualTo("PENDING");
        assertThat(jdbc.queryForObject("SELECT acked_at IS NOT NULL FROM notification WHERE id = ?", Boolean.class,
                notificationId)).isTrue();
    }

    @Test
    @DisplayName("예약 확정은 푸시하지 않는다")
    void confirmedSavesNotifyOnly() {
        publish(new CustomerNotificationEvent(memberId, NotificationType.RESERVATION_CONFIRMED, 10L, "확정"));

        assertThat(count("NOTIFY")).isOne();
        assertThat(count("PUSH")).isZero();
    }

    @Test
    @DisplayName("요청 그 자리에서 끝난 본인 예약 취소는 푸시하지 않는다")
    void selfCancelSavesNotifyOnly() {
        publish(new CustomerNotificationEvent(memberId, NotificationType.RESERVATION_CANCELED, 10L, "취소", false));

        assertThat(count("NOTIFY")).isOne();
        assertThat(count("PUSH")).isZero();
    }

    @Test
    @DisplayName("점주 취소·늦게 확정된 예약 취소는 푸시한다")
    void pushCancelSavesPush() {
        publish(new CustomerNotificationEvent(memberId, NotificationType.RESERVATION_CANCELED, 10L, "취소", true));

        assertThat(count("NOTIFY")).isOne();
        assertThat(count("PUSH")).isOne();
    }

    @Test
    @DisplayName("같은 알림을 다시 발행해도 PUSH는 하나다")
    void samePublishSkipsDuplicatePush() {
        var event = new CustomerNotificationEvent(memberId, NotificationType.WAITING_EXPIRED, 10L, "만료");
        publish(event);
        publish(event);

        assertThat(count("PUSH")).isOne();
    }

    @Test
    @DisplayName("업무 TX가 롤백되면 PUSH도 남지 않는다")
    void rollbackRemovesPush() {
        transactionTemplate.executeWithoutResult(status -> {
            publisher.publishEvent(new CustomerNotificationEvent(memberId, NotificationType.WAITING_EXPIRED, 10L, "만료"));
            status.setRollbackOnly();
        });

        assertThat(count("PUSH")).isZero();
    }

    private void publish(CustomerNotificationEvent event) {
        transactionTemplate.executeWithoutResult(status -> publisher.publishEvent(event));
    }

    private String pushStatus() {
        return jdbc.queryForObject("SELECT status FROM notification_job WHERE kind = 'PUSH' AND member_id = ?",
                String.class, memberId);
    }

    private Map<String, Object> job(String kind) {
        return jdbc.queryForMap("""
                SELECT job_key, event_type, target_id, payload::text AS payload
                FROM notification_job WHERE member_id = ? AND kind = ?""", memberId, kind);
    }

    private int count(String kind) {
        return jdbc.queryForObject("SELECT count(*) FROM notification_job WHERE member_id = ? AND kind = ?",
                Integer.class, memberId, kind);
    }
}
