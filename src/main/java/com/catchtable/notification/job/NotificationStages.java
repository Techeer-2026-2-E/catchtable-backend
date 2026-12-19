package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import com.catchtable.notification.entity.NotificationJobKind;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

// N3 단계적 전달 (notification.staged.enabled). SSE → (3초 안에 확인 없으면) 웹 푸시 → (호출만, 30초 안에 확인 없으면) 알림톡.
// 다음 단계는 업무 TX에서 "보류"(먼 미래 시각)로 미리 저장하고, 앞 단계 결과를 기록하는 TX에서 실행 시각을 정한다.
// 타이머가 DB 행이라 앱이 죽어도 사라지지 않고, 기존 작업 테이블의 lease·재시도·SKIP LOCKED를 그대로 쓴다.
@Slf4j
@Component
public class NotificationStages {

    // 앞 단계가 끝나기 전까지의 실행 시각 (자바 시각으로도 읽을 수 있는 값)
    public static final OffsetDateTime HELD = OffsetDateTime.parse("9999-12-31T00:00:00Z");
    static final Duration SSE_ACK_WINDOW = Duration.ofSeconds(3);
    static final Duration PUSH_ACK_WINDOW = Duration.ofSeconds(30);

    public enum Channel { SSE, PUSH }

    private final boolean enabled;
    private final boolean replayEnabled;
    private final JdbcTemplate jdbc;
    private final ObjectMapper mapper;
    private final Clock clock;
    private final MeterRegistry meters;
    private final ObjectProvider<NotificationJobWorker> workers; // 워커 → 처리기 → 단계의 순환을 피해 늦게 찾는다
    private static final long WAKE_BUCKET_MILLIS = 250;
    private final java.util.Set<Long> scheduledWakes = java.util.concurrent.ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timers = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("notification-stage-timer").factory());

    @Autowired
    public NotificationStages(@Value("${notification.staged.enabled:false}") boolean enabled,
                              @Value("${notification.replay.enabled:false}") boolean replayEnabled,
                              JdbcTemplate jdbc, ObjectMapper mapper, Clock clock, MeterRegistry meters,
                              ObjectProvider<NotificationJobWorker> workers) {
        // 확인 API는 알림함 id(= N2의 SSE eventId)로 알림을 가리킨다. N2 없이 켜면 탭이 확인할 수 없어
        // 모든 알림이 3초 뒤 푸시·알림톡으로 넘어가므로, 조용히 잘못 동작하는 대신 기동을 막는다
        if (enabled && !replayEnabled) {
            throw new IllegalStateException(
                    "notification.staged.enabled=true는 notification.replay.enabled=true와 함께 켜야 합니다.");
        }
        this.enabled = enabled;
        this.replayEnabled = replayEnabled;
        this.jdbc = jdbc;
        this.mapper = mapper;
        this.clock = clock;
        this.meters = meters;
        this.workers = workers;
    }

    public boolean enabled() {
        return enabled;
    }

    // 작업 결과를 기록하는 TX 안에서 호출 (NotificationJobProcessor). 다음 단계의 실행 시각을 정한다.
    // 끈 앱도 켠 앱이 남긴 보류 단계를 바로 풀어 기존 동시 발송처럼 만든다 (검토 M3: 켠 앱·끈 앱이 섞인 경우)
    void finished(NotificationJob job) {
        OffsetDateTime at = job.getFinishedAt();
        switch (job.getKind()) {
            case NOTIFY -> {
                String pushKey = job.getJobKey() + ":PUSH";
                if (!enabled) {
                    if (jdbc.update("""
                            update notification_job set not_before = null
                            where kind = 'PUSH' and job_key = ? and status = 'PENDING' and not_before is not null
                            """, pushKey) > 0) wakePushAfterCommit(at);
                    // 단계 알림톡은 알림함 id로만 이어지므로 재전송(N2)이 꺼진 앱이 남긴 것은 없다 (검토 F6)
                    if (replayEnabled) releaseAlimtalk(inboxId(job), at);
                    return;
                }
                Long notificationId = inboxId(job);
                lockAlimtalk(notificationId); // PUSH 결과 기록과 순서를 맞춘다 (검토 F1)
                // SSE로 썼으면 3초 기다려 확인을 받고, 연결이 없었으면(또는 보낼 수 없었으면) 바로 다음 단계.
                // 이미 더 이른 시각(호출의 생성 + 3초 상한)이 정해져 있으면 그대로 둔다
                OffsetDateTime next = job.getResult() == NotificationJobResult.SENT ? at.plus(SSE_ACK_WINDOW) : at;
                int released = jdbc.update("""
                        update notification_job set not_before = ?
                        where kind = 'PUSH' and job_key = ? and status = 'PENDING' and not_before > ?
                        """, next, pushKey, next);
                if (released > 0) wakePushAfterCommit(next);
                Step push = step("PUSH", pushKey);
                if (push == null) {
                    releaseAlimtalk(notificationId, next); // 웹 푸시 단계가 없으면(꺼짐 등) 알림톡이 SSE 다음 단계다
                } else if (push.finished() && push.result() != NotificationJobResult.SENT
                        && push.result() != NotificationJobResult.ACKED) {
                    // 호출 상한으로 먼저 끝난 푸시가 보내지 못했다(구독 없음 등). SSE 확인 대기 뒤 알림톡
                    releaseAlimtalk(notificationId, next);
                }
            }
            case PUSH -> {
                if (!enabled) {
                    if (replayEnabled) releaseAlimtalk(inboxId(job), at);
                    return;
                }
                if (job.getResult() == NotificationJobResult.ACKED) return;
                Long notificationId = inboxId(job);
                if (job.getResult() == NotificationJobResult.SENT) {
                    releaseAlimtalk(notificationId, at.plus(PUSH_ACK_WINDOW));
                } else {
                    // 푸시를 보내지 못했다. SSE를 보냈으면 그 결과 + 3초까지는 확인을 기다리고(검토 F1),
                    // SSE가 아직 결과를 남기지 않았으면 보류로 두어 NOTIFY 결과 기록 때 푼다. 연결이 없었으면 바로
                    lockAlimtalk(notificationId);
                    String notifyKey = job.getJobKey().substring(0, job.getJobKey().length() - ":PUSH".length());
                    Step notify = step("NOTIFY", notifyKey);
                    if (notify == null || notify.finished()) {
                        OffsetDateTime next = notify != null && notify.result() == NotificationJobResult.SENT
                                && notify.finishedAt().plus(SSE_ACK_WINDOW).isAfter(at)
                                ? notify.finishedAt().plus(SSE_ACK_WINDOW) : at;
                        releaseAlimtalk(notificationId, next);
                    }
                }
                afterCommit(() -> meters.counter("notification.staged.escalations", "to", "push").increment());
            }
            case REFRESH, QUEUE, REFRESH_APP, QUEUE_APP -> { }
        }
    }

    private record Step(String status, NotificationJobResult result, OffsetDateTime finishedAt) {
        boolean finished() {
            return "DONE".equals(status) || "FAILED".equals(status);
        }
    }

    private Step step(String kind, String jobKey) {
        List<Step> found = jdbc.query("""
                select status, result, finished_at from notification_job where kind = ? and job_key = ?
                """, (rs, i) -> new Step(rs.getString("status"),
                        rs.getString("result") == null ? null : NotificationJobResult.valueOf(rs.getString("result")),
                        rs.getObject("finished_at", OffsetDateTime.class)), kind, jobKey);
        return found.isEmpty() ? null : found.getFirst();
    }

    // 같은 알림의 NOTIFY·PUSH 결과 기록이 동시에 와도 하나씩 판단하게 알림톡 행을 잠근다.
    // READ COMMITTED라 잠금을 얻은 뒤의 조회는 먼저 커밋한 쪽의 결과를 본다
    private void lockAlimtalk(Long notificationId) {
        if (notificationId == null) return;
        jdbc.query("select id from alimtalk_outbox where notification_id = ? for update",
                (rs, i) -> rs.getObject(1), notificationId);
    }

    // 끈 상태로 기동하면 켠 상태에서 남은 보류 단계를 모두 푼다(기존 동시 발송과 같게). W3의 clearWhenDisabled와 같은 방식
    @PostConstruct
    void releaseHeldWhenDisabled() {
        if (enabled) return;
        try {
            int pushes = jdbc.update("""
                    update notification_job set not_before = null
                    where kind = 'PUSH' and status = 'PENDING' and not_before is not null
                    """);
            int alimtalks = jdbc.update("""
                    update alimtalk_outbox set next_attempt_at = ?, updated_at = ?
                    where status = 'PENDING' and next_attempt_at = ?
                    """, OffsetDateTime.now(clock), OffsetDateTime.now(clock), HELD);
            if (pushes + alimtalks > 0) {
                log.info("단계적 전달 꺼짐: 보류 단계 해제 push={}, alimtalk={}", pushes, alimtalks);
            }
        } catch (RuntimeException e) {
            log.warn("보류 단계 해제 실패, 결과 기록 때 건별로 풀린다: {}", e.toString());
        }
    }

    // 다음 단계가 정해진 TX가 커밋되면 PUSH 레인을 그 시각에 깨운다 (검토 M4). 안전망(1초)을 기다리지 않는다.
    // 깨우기는 250ms 칸으로 합친다: 같은 칸에 이미 예약돼 있으면 새로 예약하지 않는다 (검토 F2)
    void wakePushAfterCommit(OffsetDateTime at) {
        afterCommit(() -> {
            NotificationJobWorker worker = workers == null ? null : workers.getIfAvailable();
            if (worker == null) return;
            long delay = Math.max(0, Duration.between(OffsetDateTime.now(clock), at).toMillis());
            if (delay == 0) {
                worker.wake(NotificationJobKind.PUSH);
                return;
            }
            long now = System.currentTimeMillis();
            long bucket = (now + delay + WAKE_BUCKET_MILLIS - 1) / WAKE_BUCKET_MILLIS;
            if (!scheduledWakes.add(bucket)) return;
            try {
                timers.schedule(() -> {
                    scheduledWakes.remove(bucket);
                    worker.wake(NotificationJobKind.PUSH);
                }, bucket * WAKE_BUCKET_MILLIS - now, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException stopped) {
                scheduledWakes.remove(bucket); // 종료 중
            }
        });
    }

    int scheduledWakes() {
        return scheduledWakes.size();
    }

    @PreDestroy
    void stopTimers() {
        timers.shutdownNow();
    }

    private void releaseAlimtalk(Long notificationId, OffsetDateTime at) {
        if (notificationId == null) return;
        jdbc.update("""
                update alimtalk_outbox set next_attempt_at = ?, updated_at = ?
                where notification_id = ? and status = 'PENDING' and next_attempt_at = ?
                """, at, OffsetDateTime.now(clock), notificationId, HELD);
    }

    // 확인된 알림의 보류·대기 단계는 보내지 않는다 (PushJobSender가 보내기 직전에 확인)
    boolean isAcked(NotificationJob job) {
        Long notificationId = inboxId(job);
        if (notificationId == null) return false;
        List<Boolean> acked = jdbc.queryForList(
                "select acked_at is not null from notification where id = ?", Boolean.class, notificationId);
        return !acked.isEmpty() && acked.getFirst();
    }

    // 수신 확인. 없는 알림·남의 알림이면 false(404). 두 번째부터는 아무것도 바꾸지 않고 true(204)
    @Transactional
    public boolean ack(Long memberId, Long notificationId, Channel channel) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<Acked> first = jdbc.query("""
                update notification set acked_at = ?, ack_channel = ?
                where id = ? and member_id = ? and acked_at is null
                returning created_at, event_key
                """, (rs, i) -> new Acked(rs.getObject("created_at", OffsetDateTime.class), rs.getString("event_key")),
                now, channel.name(), notificationId, memberId);
        if (first.isEmpty()) {
            return Boolean.TRUE.equals(jdbc.queryForObject(
                    "select exists (select 1 from notification where id = ? and member_id = ?)",
                    Boolean.class, notificationId, memberId));
        }
        if (enabled) {
            // 아직 보내지 않은 다음 단계를 취소한다. 이미 가져간(PROCESSING) 푸시는 보내기 직전 확인에서 멈춘다
            jdbc.update("""
                    update notification_job set status = 'DONE', result = 'ACKED', finished_at = ?, lease_until = null
                    where kind = 'PUSH' and job_key = ? and status = 'PENDING'
                    """, now, first.getFirst().eventKey() + ":" + memberId + ":PUSH");
            jdbc.update("""
                    update alimtalk_outbox set status = 'SKIPPED', last_error_code = 'ACKED', updated_at = ?
                    where notification_id = ? and status = 'PENDING'
                    """, now, notificationId);
        }
        Duration latency = Duration.between(first.getFirst().createdAt(), now);
        afterCommit(() -> {
            meters.counter("notification.acks", "channel", channel.name()).increment();
            Timer.builder("notification.ack.latency")
                    .description("알림 생성부터 첫 수신 확인까지")
                    .tag("channel", channel.name())
                    .publishPercentileHistogram()
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(Duration.ofMinutes(5))
                    .register(meters)
                    .record(latency.isNegative() ? Duration.ZERO : latency);
        });
        return true;
    }

    private record Acked(OffsetDateTime createdAt, String eventKey) {}

    // N2를 켠 서버의 작업 본문 eventId = 알림함 id
    private Long inboxId(NotificationJob job) {
        String eventId;
        try {
            eventId = mapper.readTree(job.getPayload()).path("eventId").asText();
        } catch (Exception e) {
            return null;
        }
        // UUID(재전송이 꺼진 때의 eventId)는 예외 없이 건너뛴다 (검토 F6)
        if (eventId.isEmpty() || eventId.length() > 18 || !eventId.chars().allMatch(Character::isDigit)) return null;
        return Long.valueOf(eventId);
    }

    private static void afterCommit(Runnable action) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            action.run();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                action.run();
            }
        });
    }
}
