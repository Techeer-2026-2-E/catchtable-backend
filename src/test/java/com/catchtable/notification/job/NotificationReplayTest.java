package com.catchtable.notification.job;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.payment.PaymentTestData;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anySet;
import static org.mockito.Mockito.*;

// N2 재전송을 N1 앱 간 전달과 함께 켠 상태
@SpringBootTest(properties = {"notification.replay.enabled=true", "notification.cluster.enabled=true"})
class NotificationReplayTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;
    @Autowired NotificationReplayer replayer;
    @Autowired ObjectMapper mapper;
    @Autowired MeterRegistry meters;

    private Long member;

    @BeforeEach
    void prepare() {
        member = new PaymentTestData(jdbc).member("CUSTOMER");
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM notification_connection WHERE member_id = ?", member);
        jdbc.update("DELETE FROM member WHERE id = ?", member); // 알림함·작업·설정은 함께 지워진다
    }

    @Test
    void theEventIdOfACustomerNotificationIsItsInboxId() throws Exception {
        long inboxId = notifyInTransaction(NotificationType.RESERVATION_CONFIRMED, "확정");

        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM notification_job WHERE member_id = ? AND kind = 'NOTIFY'", String.class, member);
        assertThat(mapper.readTree(payload).get("eventId").asText()).isEqualTo(String.valueOf(inboxId));
    }

    @Test
    void aMemberReconnectingToAnotherAppGetsWhatItMissed() throws Exception {
        // 회원은 다른 앱에 연결돼 있었다. 그 앱에서 첫 알림까지 받고 끊겼다
        String otherApp = "other-app-" + member;
        jdbc.update("INSERT INTO notification_connection (member_id, instance_id, seen_at) VALUES (?, ?, now())",
                member, otherApp);
        long received = notifyInTransaction(NotificationType.RESERVATION_CONFIRMED, "확정");
        long missed1 = notifyInTransaction(NotificationType.RESERVATION_CHANGED, "변경");
        long missed2 = notifyInTransaction(NotificationType.RESERVATION_CANCELED, "취소");
        backdate(received, missed1, missed2); // 순번 역전 보정 창 밖

        // 이 앱으로 다시 연결: 재전송은 DB 알림함 기준이라 연결이 어느 앱에 있었는지와 무관하다
        double requests = meters.counter("notification.replay.requests").count();
        double sent = meters.counter("notification.replay.events").count();
        SseEmitter emitter = mock(SseEmitter.class);
        replayer.replayAsync(member, received, emitter);

        org.mockito.ArgumentCaptor<Set<ResponseBodyEmitter.DataWithMediaType>> captor = org.mockito.ArgumentCaptor.captor();
        // send(Set)는 synchronized라 verify(timeout)으로 기다리면 모니터를 잡아 재전송 스레드를 막는다. 지표로 기다린다
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> meters.counter("notification.replay.events").count() == sent + 2);
        verify(emitter).send(captor.capture());
        String raw = captor.getValue().stream().map(d -> String.valueOf(d.getData())).collect(Collectors.joining());
        assertThat(raw).contains("id:" + missed1 + "\nevent:RESERVATION_CHANGED\n");
        assertThat(raw).contains("id:" + missed2 + "\nevent:RESERVATION_CANCELED\n");
        assertThat(raw.indexOf("id:" + missed1)).isLessThan(raw.indexOf("id:" + missed2));
        assertThat(raw).doesNotContain("id:" + received + "\n");
        assertThat(meters.counter("notification.replay.requests").count()).isEqualTo(requests + 1);
        assertThat(meters.counter("notification.replay.events").count()).isEqualTo(sent + 2);

        // 실시간 때 만든 본문을 그대로 쓴다 (eventId = 알림함 id)
        ObjectNode first = replayer.missed(member, received).getFirst();
        assertThat(first.get("eventId").asText()).isEqualTo(String.valueOf(missed1));
        assertThat(first.get("message").asText()).isEqualTo("변경");
        assertThat(first.get("targetId").asLong()).isEqualTo(10L);
    }

    @Test
    void sendsTheLatestHundredInOrderSkippingDeletedDisabledAndStaleCalls() {
        long first = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now().minusHours(1));
        for (int i = 0; i < 104; i++) inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now().minusHours(1));
        long deleted = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now().minusHours(1));
        jdbc.update("UPDATE notification SET deleted_at = now() WHERE id = ?", deleted);
        jdbc.update("""
                INSERT INTO member_notification_setting (member_id, reservation_enabled, waiting_enabled, created_at, updated_at)
                VALUES (?, false, true, now(), now())""", member);
        long disabled = inbox(NotificationType.RESERVATION_CONFIRMED, OffsetDateTime.now().minusHours(1));
        long staleCall = inbox(NotificationType.WAITING_CALLED, OffsetDateTime.now().minusHours(1)); // 없는 웨이팅

        List<Long> ids = replayer.missed(member, first - 1).stream()
                .map(n -> Long.parseLong(n.get("eventId").asText())).toList();

        assertThat(ids).isSorted().doesNotContain(deleted, disabled, staleCall);
        // 최근 100건(지운 것 제외)에서 꺼둔 종류·끝난 호출을 거른다
        assertThat(ids).hasSize(98).last().isEqualTo(deleted - 1);
        assertThat(replayer.missed(member, first - 1).getFirst().get("payload").isNull()).isTrue();
    }

    @Test
    void recentNotificationsBelowTheLastEventIdAreSentAgain() {
        long old = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now().minusMinutes(1));
        long lateCommit = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now()); // 작은 id가 늦게 커밋된 경우
        long last = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now());

        List<String> ids = replayer.missed(member, last).stream().map(n -> n.get("eventId").asText()).toList();

        assertThat(ids).containsExactly(String.valueOf(lateCommit)).doesNotContain(String.valueOf(old));
    }

    // Last-Event-ID 0(알림이 없던 회원의 connect id)도 최근 100건 상한을 지킨다
    @Test
    void zeroMeansTheLatestHundred() {
        long last = 0;
        for (int i = 0; i < 105; i++) last = inbox(NotificationType.RESERVATION_CANCELED, OffsetDateTime.now().minusHours(1));
        List<Long> ids = replayer.missed(member, 0).stream().map(n -> Long.parseLong(n.get("eventId").asText())).toList();
        assertThat(ids).hasSize(NotificationReplayer.LIMIT).isSorted().last().isEqualTo(last);
        assertThat(replayer.connectId(member, null)).isEqualTo(String.valueOf(last)); // 첫 연결: 현재 최대 id
        assertThat(replayer.connectId(member, 0L)).isEqualTo("0");                    // 재접속: 받은 기준 그대로
    }

    @Test
    void lastEventIdComesFromTheHeaderThenTheQuery() {
        assertThat(NotificationReplayer.lastEventId("12", "5")).isEqualTo(12L);
        assertThat(NotificationReplayer.lastEventId("3f2c9a1e-0000-0000-0000-000000000000", "5")).isEqualTo(5L);
        assertThat(NotificationReplayer.lastEventId(null, null)).isNull();
        assertThat(NotificationReplayer.lastEventId("0", "abc")).isZero(); // 알림함이 비어 있던 회원의 connect id
        assertThat(NotificationReplayer.lastEventId("-1", "abc")).isNull();
    }

    @Test
    void nothingIsReplayedWithoutALastEventId() throws Exception {
        SseEmitter emitter = mock(SseEmitter.class);
        replayer.replayAsync(member, null, emitter);
        Thread.sleep(300); // verify(after)는 synchronized send의 모니터를 잡으므로 쓰지 않는다
        verifyNoInteractions(emitter);
    }

    private long notifyInTransaction(NotificationType type, String message) {
        tx.executeWithoutResult(s -> events.publishEvent(new CustomerNotificationEvent(member, type, 10L, message)));
        return jdbc.queryForObject("SELECT max(id) FROM notification WHERE member_id = ?", Long.class, member);
    }

    private void backdate(long... ids) {
        for (long id : ids) {
            jdbc.update("UPDATE notification SET created_at = created_at - interval '1 minute' WHERE id = ?", id);
        }
    }

    private long inbox(NotificationType type, OffsetDateTime createdAt) {
        return jdbc.queryForObject("""
                INSERT INTO notification (member_id, target_id, type, message, event_key, created_at)
                VALUES (?, 999999999, ?, 'm', gen_random_uuid()::text, ?) RETURNING id""",
                Long.class, member, type.name(), createdAt);
    }
}
