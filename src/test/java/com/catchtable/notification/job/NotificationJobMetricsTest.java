package com.catchtable.notification.job;

import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.payment.PaymentTestData;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class NotificationJobMetricsTest {
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-18T03:00:00Z"), ZoneId.of("Asia/Seoul"));
    // 다른 테스트가 남긴 미처리 작업보다 확실히 오래된 시각
    private static final OffsetDateTime OLD = OffsetDateTime.parse("2000-01-01T00:00:00Z");

    @Autowired JdbcTemplate jdbc;

    @Test
    @Transactional
    void refreshCountsOpenJobsPerLaneAndAgesTheOldest() {
        var meters = new SimpleMeterRegistry();
        var metrics = new NotificationJobMetrics(jdbc, CLOCK, meters);
        metrics.refresh();
        double notifyPending = open(meters, "notify", "PENDING");
        double fanoutProcessing = open(meters, "fanout", "PROCESSING");
        double pushPending = open(meters, "push", "PENDING");

        var data = new PaymentTestData(jdbc);
        long owner = data.member("OWNER");
        long store = data.store(owner);
        insert("NOTIFY", owner, null, null, "metrics-" + owner, OLD);
        insert("QUEUE", null, store, LocalDate.of(2030, 1, 2), null, OLD.plusHours(1));
        jdbc.update("""
                UPDATE notification_job SET status = 'PROCESSING', attempt_count = 1,
                    started_at = created_at, lease_until = created_at
                WHERE kind = 'QUEUE' AND store_id = ?""", store);
        insert("PUSH", owner, null, null, "metrics-" + owner + ":PUSH", OLD.plusHours(2));
        metrics.refresh();

        assertThat(open(meters, "notify", "PENDING")).isEqualTo(notifyPending + 1);
        assertThat(open(meters, "fanout", "PROCESSING")).isEqualTo(fanoutProcessing + 1);
        assertThat(open(meters, "push", "PENDING")).isEqualTo(pushPending + 1);
        long now = CLOCK.instant().getEpochSecond();
        assertThat(age(meters, "notify")).isEqualTo(now - OLD.toEpochSecond());
        assertThat(age(meters, "fanout")).isEqualTo(now - OLD.plusHours(1).toEpochSecond());
        assertThat(age(meters, "push")).isEqualTo(now - OLD.plusHours(2).toEpochSecond());
    }

    @Test
    void finishedJobsAreCountedByResultAndSentOnesAreTimed() {
        var meters = new SimpleMeterRegistry();
        var metrics = new NotificationJobMetrics(null, CLOCK, meters);
        var created = OffsetDateTime.now(CLOCK);

        metrics.finished(completed(created, created.plusSeconds(2), NotificationJobResult.SENT));
        metrics.finished(completed(created, created.plusSeconds(9), NotificationJobResult.NO_CONNECTION));

        assertThat(meters.get("notification.job.results").tags("lane", "notify", "result", "SENT").counter().count())
                .isEqualTo(1);
        assertThat(meters.get("notification.job.results").tags("lane", "notify", "result", "NO_CONNECTION").counter().count())
                .isEqualTo(1);
        var delivery = meters.get("notification.job.delivery").tags("lane", "notify").timer();
        assertThat(delivery.count()).isEqualTo(1);
        assertThat(delivery.totalTime(TimeUnit.SECONDS)).isEqualTo(2);
    }

    // 다른 스레드의 갱신이 끼지 않게 메트릭 객체를 따로 만들었으므로 게이지 값은 이 테스트의 refresh 결과다
    private static double open(MeterRegistry meters, String lane, String status) {
        return meters.get("notification.job.open").tags("lane", lane, "status", status).gauge().value();
    }

    private static double age(MeterRegistry meters, String lane) {
        return meters.get("notification.job.oldest.age").tags("lane", lane).gauge().value();
    }

    private void insert(String kind, Long member, Long store, LocalDate day, String key, OffsetDateTime createdAt) {
        jdbc.update("""
                INSERT INTO notification_job
                    (kind, job_key, member_id, store_id, waiting_date, event_type, target_id, payload, status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, cast(? as jsonb), 'PENDING', ?)""",
                kind, key, member, store, day,
                member == null ? null : "RESERVATION_CANCELED", member == null ? null : 1L,
                member == null ? null : "{}", createdAt);
    }

    private static NotificationJob completed(OffsetDateTime created, OffsetDateTime finished, NotificationJobResult result) {
        var job = NotificationJob.notify("k", 1L, NotificationType.RESERVATION_CANCELED, 1L, null, "{}", created);
        job.claim(created, Duration.ofSeconds(30));
        job.complete(result, finished);
        return job;
    }
}
