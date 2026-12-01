package com.catchtable.metric;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

// 비즈니스 메트릭용 기록. 실패해도 요청은 계속 처리한다 (docs/business-metrics.md)
@Slf4j
@Component
public class BusinessMetricRecorder {

    static final int QUEUE_CAPACITY = 10_000;
    static final int MAX_REMEMBERED_MEMBERS = 100_000;
    private static final int BATCH_SIZE = 500;
    private static final String INSERT_VISIT = """
            INSERT INTO member_daily_visit (member_id, visit_date, first_seen_at)
            SELECT id, ?, ? FROM member WHERE id = ? AND user_type = 'CUSTOMER'
            ON CONFLICT DO NOTHING""";

    private record Visit(long memberId, LocalDate date, OffsetDateTime seenAt) {
    }

    private final JdbcTemplate jdbcTemplate;
    private final Clock clock;
    private final Counter droppedVisits;
    private final BlockingQueue<Visit> visits;
    private final Thread writer;

    // 그날 큐에 넣은 고객. 날짜가 바뀌거나 상한을 넘으면 비운다.
    // 헤더에는 아무 숫자나 올 수 있어서 상한이 없으면 메모리가 계속 커진다. 비워도 중복은 ON CONFLICT가 막는다
    private final Map<Long, LocalDate> recordedDates = new ConcurrentHashMap<>();
    private final int maxRemembered;
    private volatile LocalDate rememberedDay;

    @Autowired
    public BusinessMetricRecorder(JdbcTemplate jdbcTemplate, Clock clock, MeterRegistry metrics) {
        this(jdbcTemplate, clock, metrics, QUEUE_CAPACITY, MAX_REMEMBERED_MEMBERS, true);
    }

    // 테스트는 쓰기 스레드 없이 큐를 채우고 writeQueued()로 직접 비운다
    BusinessMetricRecorder(JdbcTemplate jdbcTemplate, Clock clock, MeterRegistry metrics, int capacity,
                           int maxRemembered, boolean startWriter) {
        this.jdbcTemplate = jdbcTemplate;
        this.maxRemembered = maxRemembered;
        this.clock = clock;
        this.droppedVisits = metrics.counter("business.metric.visits.dropped");
        this.visits = new ArrayBlockingQueue<>(capacity);
        this.writer = startWriter
                ? Thread.ofPlatform().daemon(true).name("business-metric-writer").start(this::writeLoop)
                : null;
    }

    // 요청 스레드는 큐에 넣기만 하고 바로 돌아간다. 개점처럼 첫 요청이 몰려도 DB 연결을 쓰지 않는다
    public void recordVisit(long memberId) {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(rememberedDay) || recordedDates.size() >= maxRemembered) {
            recordedDates.clear();
            rememberedDay = today;
        }
        if (today.equals(recordedDates.put(memberId, today))) {
            return;
        }
        if (!visits.offer(new Visit(memberId, today, OffsetDateTime.now(clock)))) {
            // 큐가 가득 차면 기록만 버린다. 표시를 지워 그 고객의 다음 요청이 다시 기록하게 한다
            recordedDates.remove(memberId, today);
            droppedVisits.increment();
        }
    }

    public void recordSearch(String keyword, boolean filtered, int resultCount) {
        try {
            jdbcTemplate.update("""
                    INSERT INTO store_search_log (keyword, filtered, result_count, searched_at)
                    VALUES (?, ?, ?, ?)""", keyword, filtered, resultCount, OffsetDateTime.now(clock));
        } catch (DataAccessException e) {
            log.warn("검색 기록 실패: {}", e.toString());
        }
    }

    private void writeLoop() {
        while (!Thread.currentThread().isInterrupted()) {
            try {
                Visit first = visits.poll(1, TimeUnit.SECONDS);
                if (first != null) {
                    List<Visit> batch = new ArrayList<>(BATCH_SIZE);
                    batch.add(first);
                    visits.drainTo(batch, BATCH_SIZE - 1);
                    write(batch);
                }
            } catch (InterruptedException e) {
                return;
            } catch (RuntimeException e) {
                log.warn("접속 기록 쓰기 스레드 오류: {}", e.toString());
            }
        }
    }

    // 테스트용: 지금 큐에 있는 기록을 한 번에 쓴다
    void writeQueued() {
        List<Visit> batch = new ArrayList<>();
        visits.drainTo(batch);
        if (!batch.isEmpty()) {
            write(batch);
        }
    }

    private void write(List<Visit> batch) {
        try {
            jdbcTemplate.batchUpdate(INSERT_VISIT,
                    batch.stream().map(v -> new Object[]{v.date(), v.seenAt(), v.memberId()}).toList());
        } catch (DataAccessException e) {
            // 쓰지 못한 고객은 다음 요청에서 다시 기록되도록 표시를 지운다
            batch.forEach(v -> recordedDates.remove(v.memberId(), v.date()));
            log.warn("접속 기록 실패: {}건, {}", batch.size(), e.toString());
        }
    }

    // 종료 때 큐에 남은 접속 기록은 버린다. 통계용이고, 재시작 후 그 고객의 다음 요청이 다시 기록한다
    @PreDestroy
    void close() {
        if (writer != null) {
            writer.interrupt();
        }
    }
}
