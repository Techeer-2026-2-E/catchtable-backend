package com.catchtable.notification.job;

import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.payment.PaymentTestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

// 고도화 마이그레이션(V58~V62, V58.1)을 모두 적용한 DB에서 이전 JAR(origin/dev 14efb12)의 합치기 SQL이 그대로 동작해야 한다.
// 롤백·혼합 배포·"도입 전" 측정 DB 재사용에서 업무 TX가 깨지지 않게 한다 (검토 H1)
@SpringBootTest
class NotificationLegacySqlTest {
    // origin/dev NotificationJobRepository.coalesceRefresh 원문
    private static final String LEGACY_REFRESH = """
            insert into notification_job (kind, store_id, status, created_at)
            values ('REFRESH', ?, 'PENDING', ?)
            on conflict (store_id) where kind = 'REFRESH' and status = 'PENDING'
            do update set created_at = notification_job.created_at
            """;
    // origin/dev NotificationJobRepository.coalesceQueue 원문
    private static final String LEGACY_QUEUE = """
            insert into notification_job (kind, store_id, waiting_date, status, created_at)
            values ('QUEUE', ?, ?, 'PENDING', ?)
            on conflict (store_id, waiting_date) where kind = 'QUEUE' and status = 'PENDING'
            do update set created_at = notification_job.created_at
            """;

    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationJobRepository jobs;
    private Long owner;
    private Long store;

    @BeforeEach
    void prepare() {
        var data = new PaymentTestData(jdbc);
        owner = data.member("OWNER");
        store = data.store(owner);
    }

    @AfterEach
    void cleanup() {
        new PaymentTestData(jdbc).deleteStore(store, List.of(owner));
    }

    @Test
    void theOldCoalesceSqlStillMergesPendingJobs() {
        var day = LocalDate.of(2030, 1, 4);
        var now = OffsetDateTime.now();
        // 앱 몫 작업이 같은 매장에 있어도 원래 인덱스와 겹치지 않는다
        jobs.insertRefreshForInstance(store, "other-app", now);
        jobs.insertQueueForInstance(store, day, "other-app", now);

        assertThat(jdbc.update(LEGACY_REFRESH, store, now)).isEqualTo(1);
        assertThat(jdbc.update(LEGACY_REFRESH, store, now.plusSeconds(1))).isEqualTo(1);
        assertThat(jdbc.update(LEGACY_QUEUE, store, day, now)).isEqualTo(1);
        assertThat(jdbc.update(LEGACY_QUEUE, store, day, now.plusSeconds(1))).isEqualTo(1);

        assertThat(count("REFRESH")).isEqualTo(1);
        assertThat(count("QUEUE")).isEqualTo(1);
        assertThat(count("REFRESH_APP")).isEqualTo(1);
        assertThat(count("QUEUE_APP")).isEqualTo(1);
        // 지금 JAR의 합치기도 같은 행으로 합쳐진다
        assertThat(jobs.coalesceRefresh(store, now)).isEqualTo(1);
        assertThat(count("REFRESH")).isEqualTo(1);
    }

    private long count(String kind) {
        return jdbc.queryForObject("SELECT count(*) FROM notification_job WHERE store_id = ? AND kind = ? AND status = 'PENDING'",
                Long.class, store, kind);
    }
}
