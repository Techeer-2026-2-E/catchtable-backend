package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

// 알림 작업 지표. 적체(건수·가장 오래된 나이)는 DB를 5초마다 한 번만 세어 두고, 스크레이프는 그 값을 읽는다.
// 적체 게이지는 DB 값이라 앱이 여러 대여도 같은 값을 내므로 Grafana에서 max로 본다.
@Slf4j
@Component
public class NotificationJobMetrics {

    static final List<String> LANES = List.of("notify", "fanout", "push");
    static final List<String> OPEN_STATUSES = List.of("PENDING", "PROCESSING");

    // 미완료 행만 센다. 두 상태 모두 부분 인덱스가 있어 끝난 작업(최대 7일 보관)은 읽지 않는다
    // 나이는 실행할 수 있게 된 시각부터 잰다(N3 단계 대기 중인 푸시는 대기가 끝난 뒤부터). 건수에는 대기 중인 푸시도 들어간다
    private static final String OPEN_JOBS = """
            select kind, status, count(*) as jobs,
                   min(greatest(created_at, not_before)) filter (where not_before is null or not_before <= now()) as oldest
            from notification_job
            where status in ('PENDING', 'PROCESSING')
            group by kind, status
            """;

    private record Snapshot(Map<String, Long> counts, Map<String, OffsetDateTime> oldest) {}

    private final JdbcTemplate jdbc;
    private final Clock clock;
    private final MeterRegistry meters;
    private volatile Snapshot snapshot = new Snapshot(Map.of(), Map.of());

    public NotificationJobMetrics(JdbcTemplate jdbc, Clock clock, MeterRegistry meters) {
        this.jdbc = jdbc;
        this.clock = clock;
        this.meters = meters;
        for (String lane : LANES) {
            Gauge.builder("notification.job.oldest.age", this, m -> m.oldestAgeSeconds(lane))
                    .description("가장 오래된 미처리(PENDING·PROCESSING) 작업의 생성 후 경과 시간")
                    .baseUnit("seconds").tag("lane", lane).register(meters);
            for (String status : OPEN_STATUSES) {
                Gauge.builder("notification.job.open", this, m -> m.count(lane, status))
                        .description("미처리 작업 건수")
                        .tags("lane", lane, "status", status).register(meters);
            }
        }
    }

    static String lane(NotificationJobKind kind) {
        return switch (kind) {
            case NOTIFY -> "notify";
            case REFRESH, QUEUE, REFRESH_APP, QUEUE_APP -> "fanout";
            case PUSH -> "push";
        };
    }

    @Scheduled(fixedDelay = 5000)
    public void refresh() {
        try {
            Map<String, Long> counts = new HashMap<>();
            Map<String, OffsetDateTime> oldest = new HashMap<>();
            jdbc.query(OPEN_JOBS, rs -> {
                String lane = lane(NotificationJobKind.valueOf(rs.getString("kind")));
                counts.merge(lane + ":" + rs.getString("status"), rs.getLong("jobs"), Long::sum);
                OffsetDateTime first = rs.getObject("oldest", OffsetDateTime.class);
                if (first != null) oldest.merge(lane, first, (a, b) -> a.isBefore(b) ? a : b);
            });
            snapshot = new Snapshot(counts, oldest);
        } catch (DataAccessException e) {
            log.warn("알림 작업 지표 갱신 실패, 이전 값 유지: {}", e.toString());
        }
    }

    // 끝난 작업 1건 (커밋 뒤 호출). 결과별 건수, 전송한 작업은 생성→전송 완료 지연도 남긴다
    void finished(NotificationJob job) {
        String lane = lane(job.getKind());
        meters.counter("notification.job.results", "lane", lane, "result", job.getResult().name()).increment();
        if (job.getResult() == NotificationJobResult.SENT) {
            Timer.builder("notification.job.delivery")
                    .description("작업 생성부터 전송 완료까지")
                    .tag("lane", lane)
                    .publishPercentileHistogram()
                    .minimumExpectedValue(Duration.ofMillis(1))
                    .maximumExpectedValue(Duration.ofMinutes(2))
                    .register(meters)
                    .record(Duration.between(job.getCreatedAt(), job.getFinishedAt()));
        }
    }

    private double count(String lane, String status) {
        return snapshot.counts().getOrDefault(lane + ":" + status, 0L);
    }

    // 나이는 스크레이프 시각 기준으로 계산한다. 마지막 갱신 뒤 처리된 작업은 다음 갱신(최대 5초)까지 남아 보인다
    private double oldestAgeSeconds(String lane) {
        OffsetDateTime first = snapshot.oldest().get(lane);
        if (first == null) return 0;
        return Math.max(0, Duration.between(first, OffsetDateTime.now(clock)).toMillis() / 1000.0);
    }
}
