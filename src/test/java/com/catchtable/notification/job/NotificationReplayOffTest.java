package com.catchtable.notification.job;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.payment.PaymentTestData;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

// notification.replay.enabled 기본값(false)은 기존과 같다: eventId는 UUID, 재전송 없음
@SpringBootTest
class NotificationReplayOffTest {

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;
    @Autowired NotificationReplayer replayer;
    @Autowired ObjectMapper mapper;

    private Long member;

    @BeforeEach
    void prepare() {
        member = new PaymentTestData(jdbc).member("CUSTOMER");
    }

    @AfterEach
    void cleanup() {
        jdbc.update("DELETE FROM member WHERE id = ?", member);
    }

    @Test
    void eventIdStaysAUuidAndNothingIsReplayed() throws Exception {
        tx.executeWithoutResult(s -> events.publishEvent(
                new CustomerNotificationEvent(member, NotificationType.RESERVATION_CONFIRMED, 10L, "확정")));
        String payload = jdbc.queryForObject(
                "SELECT payload::text FROM notification_job WHERE member_id = ? AND kind = 'NOTIFY'", String.class, member);
        String eventId = mapper.readTree(payload).get("eventId").asText();
        assertThat(UUID.fromString(eventId)).isNotNull();

        assertThat(replayer.connectId(member, null)).isNull(); // connect에 id를 붙이지 않는다
        SseEmitter emitter = mock(SseEmitter.class);
        replayer.replayAsync(member, 1L, emitter);
        Thread.sleep(300); // verify(after)는 synchronized send의 모니터를 잡으므로 쓰지 않는다
        verifyNoInteractions(emitter);
    }
}
