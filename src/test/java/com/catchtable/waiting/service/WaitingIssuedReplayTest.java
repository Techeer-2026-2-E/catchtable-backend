package com.catchtable.waiting.service;

import com.catchtable.notification.job.NotificationReplayer;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.Set;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

// N2 재전송을 켠 서버에서 W1 묶음 발급 알림의 eventId(= SSE id, 푸시 tag)는 알림함 id이고 재연결 때 다시 온다.
// 상속한 W1 테스트도 재전송을 켠 상태로 한 번 더 돈다.
@SpringBootTest(properties = "notification.replay.enabled=true")
class WaitingIssuedReplayTest extends BulkReceiptRegistrationTest {
    @Autowired NotificationReplayer replayer;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    final ObjectMapper mapper = new ObjectMapper();

    @Test
    void bulkIssuedNoticesUseInboxIdsAndAreReplayed() throws Exception {
        var l = lane(3);
        assertThat(complete(registration(true, true), l, 3)).isTrue();
        for (int i = 0; i < 3; i++) {
            long member = l.members().get(i);
            long inboxId = db.queryForObject("SELECT id FROM notification WHERE member_id=? AND type='WAITING_REGISTERED'", Long.class, member);
            var payload = mapper.readTree(db.queryForObject(
                    "SELECT payload::text FROM notification_job WHERE member_id=? AND kind='NOTIFY'", String.class, member));
            assertThat(payload.get("eventId").asText()).isEqualTo(String.valueOf(inboxId));
            assertThat(payload.at("/payload/receiptId").asText()).isEqualTo(l.receipts().get(i).toString());
        }

        long member = l.members().get(1);
        long inboxId = db.queryForObject("SELECT id FROM notification WHERE member_id=?", Long.class, member);
        double replayed = meters.counter("notification.replay.events").count();
        SseEmitter emitter = mock(SseEmitter.class);
        replayer.replayAsync(member, inboxId - 1, emitter);
        // send(Set)는 synchronized라 verify(timeout)이 재전송 스레드를 막는다. 지표로 기다린다(NotificationReplayTest와 같음)
        org.awaitility.Awaitility.await().atMost(java.time.Duration.ofSeconds(5))
                .until(() -> meters.counter("notification.replay.events").count() == replayed + 1);
        org.mockito.ArgumentCaptor<Set<ResponseBodyEmitter.DataWithMediaType>> sent = org.mockito.ArgumentCaptor.captor();
        verify(emitter).send(sent.capture());
        String raw = sent.getValue().stream().map(d -> String.valueOf(d.getData())).collect(Collectors.joining());
        assertThat(raw).contains("id:" + inboxId + "\nevent:WAITING_REGISTERED\n")
                .contains("\"eventId\":\"" + inboxId + "\"")
                .contains("\"receiptId\":\"" + l.receipts().get(1) + "\"").contains("\"waitNumber\":2");
    }
}
