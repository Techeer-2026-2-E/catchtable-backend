package com.catchtable.notification.job;

import com.catchtable.notification.dto.NotificationMessage;
import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.service.NotificationSettingService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyEmitter;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

// N2 재전송 (notification.replay.enabled). 재연결한 구독에 Last-Event-ID 뒤의 고객 알림을 알림함에서 다시 보낸다.
// 알림함은 DB에 있으므로 어느 앱에 다시 연결해도 같은 결과다 (N1 앱 간 전달과 무관).
@Slf4j
@Component
public class NotificationReplayer {

    static final int LIMIT = 100;
    // 같은 회원의 두 알림이 동시에 커밋되면 작은 id가 늦게 보일 수 있다. 최근 이만큼 안에 만든 알림은
    // Last-Event-ID보다 작아도 다시 보낸다 (프런트는 eventId로 중복을 거른다)
    static final Duration REORDER_WINDOW = Duration.ofSeconds(10);
    // 재연결이 몰려도 업무 쿼리가 쓸 DB 연결을 남긴다
    private static final int CONCURRENT_REPLAYS = 4;

    private static final String MISSED = """
            select n.id, n.type, n.target_id, n.message, n.created_at, j.payload::text as payload, j.call_count
            from notification n
            left join notification_job j on j.job_key = n.event_key || ':' || n.member_id
            where n.member_id = ? and n.deleted_at is null
              and (n.id > ? or (n.id <> ? and n.created_at > ?))
            order by n.id desc
            limit ?
            """;

    private final boolean enabled;
    private final JdbcTemplate jdbc;
    private final NotificationJobSender checks;
    private final NotificationSettingService settings;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final Counter requests;
    private final Counter events;
    private final Semaphore slots = new Semaphore(CONCURRENT_REPLAYS);
    private final ExecutorService runner = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("notification-replay-", 0).factory());

    public NotificationReplayer(@Value("${notification.replay.enabled:false}") boolean enabled, JdbcTemplate jdbc,
                                NotificationJobSender checks, NotificationSettingService settings,
                                ObjectMapper mapper, Clock clock, MeterRegistry meters) {
        this.enabled = enabled;
        this.jdbc = jdbc;
        this.checks = checks;
        this.settings = settings;
        this.mapper = mapper;
        this.clock = clock;
        this.requests = meters.counter("notification.replay.requests");
        this.events = meters.counter("notification.replay.events");
    }

    // Last-Event-ID 헤더가 우선, 숫자가 아니면(이전 서버의 UUID 등) 쿼리 lastEventId, 그것도 아니면 재전송 없음.
    // 0은 알림함이 비어 있던 회원의 connect id라 유효한 기준이다(그 뒤 모든 알림, 최근 LIMIT건)
    public static Long lastEventId(String header, String query) {
        Long fromHeader = nonNegative(header);
        return fromHeader != null ? fromHeader : nonNegative(query);
    }

    private static Long nonNegative(String value) {
        if (value == null || value.isBlank()) return null;
        try {
            long id = Long.parseLong(value.trim());
            return id >= 0 ? id : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // connect 이벤트의 id. 알림을 한 번도 받지 않고 끊긴 회원도 재접속 때 Last-Event-ID를 보내게 한다.
    // 재접속이면 받은 기준을 그대로 둔다(최대값으로 앞서가면 재전송 전에 끊길 때 그 사이 알림을 잃는다). 꺼져 있으면 null(id 없음)
    public String connectId(Long memberId, Long lastEventId) {
        if (!enabled) return null;
        if (lastEventId != null) return String.valueOf(lastEventId);
        return String.valueOf(jdbc.queryForObject(
                "select coalesce(max(id), 0) from notification where member_id = ? and deleted_at is null",
                Long.class, memberId));
    }

    // 구독이 준비되어 실시간 전송 대상에 들어간 뒤 호출. 그 사이 실시간 알림이 먼저 갈 수 있지만 빠지지는 않는다
    public void replayAsync(Long memberId, Long lastEventId, SseEmitter emitter) {
        if (!enabled || lastEventId == null) return;
        requests.increment();
        runner.execute(() -> {
            slots.acquireUninterruptibly();
            try {
                send(emitter, missed(memberId, lastEventId));
            } catch (IOException | IllegalStateException e) {
                log.debug("재전송 중 연결 끊김 memberId={}: {}", memberId, e.toString());
            } catch (RuntimeException e) {
                log.warn("알림 재전송 실패 memberId={}", memberId, e);
            } finally {
                slots.release();
            }
        });
    }

    // 한 번에 써서 한 번만 flush한다. 실시간 전송과 같은 이벤트 이름·본문·id
    private void send(SseEmitter emitter, List<ObjectNode> messages) throws IOException {
        if (messages.isEmpty()) return;
        var items = new LinkedHashSet<ResponseBodyEmitter.DataWithMediaType>();
        for (ObjectNode message : messages) {
            items.addAll(SseEmitter.event().id(message.get("eventId").asText())
                    .name(message.get("type").asText()).data(message).build());
        }
        emitter.send(items);
        events.increment(messages.size());
    }

    private record Row(long id, NotificationType type, long targetId, String message, OffsetDateTime createdAt,
                       String payload, Integer callCount) {}

    // 다시 보낼 고객 알림 (id 오름차순, 최근 LIMIT건). 수신 설정을 끈 종류와 끝난 호출은 뺀다
    List<ObjectNode> missed(Long memberId, long lastEventId) {
        OffsetDateTime recent = OffsetDateTime.now(clock).minus(REORDER_WINDOW);
        List<Row> rows = jdbc.query(MISSED, (rs, i) -> new Row(rs.getLong("id"),
                NotificationType.valueOf(rs.getString("type")), rs.getLong("target_id"), rs.getString("message"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getString("payload"),
                (Integer) rs.getObject("call_count")), memberId, lastEventId, lastEventId, recent, LIMIT);
        Map<NotificationType, Boolean> allowed = new HashMap<>();
        List<ObjectNode> found = new ArrayList<>();
        for (Row row : rows.reversed()) {
            if (!allowed.computeIfAbsent(row.type(), t -> settings.allows(memberId, t))) continue;
            if (row.type() == NotificationType.WAITING_CALLED
                    && isStaleCall(memberId, row.targetId(), row.callCount())) continue;
            found.add(message(row));
        }
        return found;
    }

    private boolean isStaleCall(Long memberId, long waitingId, Integer callCount) {
        var call = NotificationJob.notify("replay", memberId, NotificationType.WAITING_CALLED, waitingId, callCount,
                "{}", OffsetDateTime.now(clock));
        return checks.activeCallExpiresAt(call).isEmpty();
    }

    // 실시간 때 저장해 둔 본문(작업 보관 7일)이 있으면 그대로, 없으면 알림함 값으로 만든다(payload 없음)
    private ObjectNode message(Row row) {
        String eventId = String.valueOf(row.id());
        if (row.payload() != null) {
            try {
                ObjectNode node = (ObjectNode) mapper.readTree(row.payload());
                node.put("eventId", eventId);
                return node;
            } catch (JsonProcessingException | ClassCastException e) {
                log.warn("저장된 알림 본문을 읽을 수 없어 알림함 값으로 재전송 id={}", row.id());
            }
        }
        return mapper.valueToTree(new NotificationMessage(eventId, row.type(), row.targetId(), row.message(), null,
                row.createdAt().atZoneSameInstant(clock.getZone()).toLocalDateTime()));
    }

    @PreDestroy
    void shutdown() {
        runner.shutdownNow();
    }
}
