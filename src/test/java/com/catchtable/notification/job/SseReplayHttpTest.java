package com.catchtable.notification.job;

import com.catchtable.notification.dto.CustomerNotificationEvent;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.repository.SseEmitterRepository;
import com.catchtable.payment.PaymentTestData;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// 실제 서블릿: 알림을 받은 적 없는 회원도 connect의 id로 재접속 기준을 갖는다 (N2, 측정에서 드러난 기준 없음)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"server.address=127.0.0.1", "notification.replay.enabled=true"})
class SseReplayHttpTest {
    @LocalServerPort int port;
    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired ApplicationEventPublisher events;
    @Autowired SseEmitterRepository connections;

    @Test @Timeout(20)
    void aMemberWhoOnlyGotConnectStillGetsWhatItMissedAfterReconnecting() throws Exception {
        long customer = new PaymentTestData(jdbc).member("CUSTOMER");
        try (var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()) {
            String lastEventId;
            var first = http.send(subscribe(customer, null), HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = reader(first)) {
                String connect = frame(reader);
                assertThat(connect).contains("id:0\n", "event:connect"); // 알림함이 비어 있으면 0
                lastEventId = "0";
            }
            closeServerSide(customer);

            // 끊긴 동안 첫 고객 알림
            tx.executeWithoutResult(s -> events.publishEvent(
                    new CustomerNotificationEvent(customer, NotificationType.RESERVATION_CANCELED, 7L, "취소")));
            long missed = jdbc.queryForObject("SELECT id FROM notification WHERE member_id = ?", Long.class, customer);

            // 브라우저처럼 마지막 id(connect의 0)를 Last-Event-ID로 보내며 재접속: connect → 재전송 순서
            var second = http.send(subscribe(customer, lastEventId), HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = reader(second)) {
                assertThat(frame(reader)).contains("id:0\n", "event:connect");
                assertThat(frame(reader)).contains("id:" + missed + "\n", "event:RESERVATION_CANCELED");
            }
            closeServerSide(customer);

            // 알림이 있는 회원의 첫 연결은 현재 최대 알림함 id
            var third = http.send(subscribe(customer, null), HttpResponse.BodyHandlers.ofInputStream());
            try (var reader = reader(third)) {
                assertThat(frame(reader)).contains("id:" + missed + "\n", "event:connect");
            }
        } finally {
            closeServerSide(customer);
            jdbc.update("DELETE FROM member WHERE id = ?", customer);
        }
    }

    private HttpRequest subscribe(long member, String lastEventId) {
        var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/user/notifications/subscribe?memberId=" + member))
                .timeout(Duration.ofSeconds(5)).header("Accept", "text/event-stream");
        if (lastEventId != null) builder.header("Last-Event-ID", lastEventId);
        return builder.build();
    }

    private void closeServerSide(long member) {
        for (var emitter : connections.findAllByMemberId(member)) {
            connections.delete(member, emitter);
            emitter.complete();
        }
    }

    private static BufferedReader reader(HttpResponse<java.io.InputStream> response) {
        assertThat(response.statusCode()).isEqualTo(200);
        return new BufferedReader(new InputStreamReader(response.body(), StandardCharsets.UTF_8));
    }

    private static String frame(BufferedReader input) throws Exception {
        var body = new StringBuilder();
        String line;
        while ((line = input.readLine()) != null && !line.isEmpty()) body.append(line).append('\n');
        return body.toString();
    }
}
