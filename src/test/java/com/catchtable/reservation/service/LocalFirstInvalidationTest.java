package com.catchtable.reservation.service;

import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.payment.PaymentTestData;
import com.catchtable.waiting.WaitingBusinessHourFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

// 두 앱(서로 다른 AvailabilityCache 인스턴스, 각자의 로컬 사본)이 같은 PG·Redis를 쓴다. 이 컨텍스트의 캐시 빈은 꺼 두어
// 스케줄러가 끼어들지 않고, 각 앱의 100ms 무효화 주기는 테스트가 직접 돌린다. 시계를 고정해 로컬 사본은 무효화로만 사라진다.
@SpringBootTest(properties = {
        "availability.cache.uri=redis://${REDIS_HOST:localhost}:${REDIS_PORT:6379}/15",
        "availability.cache.prefix=ct-test-local-first:"})
class LocalFirstInvalidationTest {
    private static final String PREFIX = "ct-test-local-first:";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2030-01-20T09:00:00+09:00");
    private static final LocalDate DAY = NOW.toLocalDate();

    @TestConfiguration
    static class TimeConfig {
        @Bean @Primary Clock testClock() {
            return Clock.fixed(NOW.toInstant(), ZoneId.of("Asia/Seoul"));
        }
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired @Qualifier("availabilityRedis") RedisEndpoint redis;
    @Autowired ReservationAvailabilityService source;
    @Autowired ObjectMapper json;
    @Autowired Clock clock;
    @Autowired DataSource pool;
    @Autowired io.lettuce.core.resource.ClientResources resources;
    private PaymentTestData data;
    private Long owner;
    private Long store;

    private AvailabilityCache app(boolean localFirst) {
        return new AvailabilityCache(redis, source, json, jdbc, new SimpleMeterRegistry(), clock, true, PREFIX,
                0, Duration.ofMillis(100), pool, localFirst, false, Duration.ofSeconds(5), false, Duration.ofSeconds(5));
    }

    @BeforeEach
    void prepare() {
        data = new PaymentTestData(jdbc);
        owner = data.member("OWNER");
        store = data.store(owner);
        WaitingBusinessHourFixture.saveAllDays(jdbc, store, LocalTime.of(13, 0), LocalTime.of(22, 0));
    }

    @AfterEach
    void clean() {
        jdbc.update("UPDATE availability_cache_control SET tracking = false WHERE id = 1");
        jdbc.update("DELETE FROM availability_cache_invalidation WHERE store_id = ?", store);
        WaitingBusinessHourFixture.clear(jdbc, store);
        data.deleteStore(store, List.of(owner));
    }

    @Test
    void bothAppsDropTheirLocalCopyWellWithinTwoSecondsOfTheCommit() throws Exception {
        var a = app(true);
        var b = app(true);
        a.startTracking();
        b.startTracking();
        settle(a, b);
        assertThat(a.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(1);
        assertThat(b.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(1);
        assertThat(a.cachedLocally(store, DAY, 2)).isTrue();
        assertThat(b.cachedLocally(store, DAY, 2)).isTrue();

        try (var schedulers = Executors.newScheduledThreadPool(2)) {
            schedulers.scheduleWithFixedDelay(a::drain, 0, 100, TimeUnit.MILLISECONDS);
            schedulers.scheduleWithFixedDelay(b::drain, 0, 100, TimeUnit.MILLISECONDS);
            long committed = System.nanoTime();
            jdbc.update("INSERT INTO store_table (store_id, table_number, capacity, status) VALUES (?, 2, 4, 'ACTIVE')", store);
            // The contract allows 2s, but a copy also expires by itself 2s after it was computed. Below that bound only
            // the invalidation can explain the removal: with 100ms drains it takes about one period.
            await().atMost(Duration.ofSeconds(1)).pollInterval(Duration.ofMillis(5))
                    .until(() -> !a.cachedLocally(store, DAY, 2) && !b.cachedLocally(store, DAY, 2));
            long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - committed);
            System.out.println("local-first invalidation: commit -> both local copies gone in " + elapsed + "ms");
            schedulers.shutdownNow();
        }
        assertThat(a.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(2);
        assertThat(b.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(2);
    }

    @Test
    void theSharedRedisMarkerMovesOncePerChangeWhicheverAppDrainsFirst() {
        var a = app(true);
        var b = app(true);
        a.startTracking();
        a.get(store, DAY, 2);
        settle(a, b);
        String before = storeGeneration();
        jdbc.update("INSERT INTO store_table (store_id, table_number, capacity, status) VALUES (?, 2, 4, 'ACTIVE')", store);

        a.drain();
        String marked = storeGeneration();
        assertThat(marked).isNotEqualTo(before);
        b.drain();
        a.drain();
        assertThat(storeGeneration()).isEqualTo(marked);
        assertThat(jdbc.queryForObject("SELECT seq FROM availability_cache_cursor WHERE consumer = 'redis'", Long.class))
                .isEqualTo(jdbc.queryForObject("SELECT max(seq) FROM availability_cache_invalidation", Long.class));
    }

    // Off: the drainer marks Redis and deletes the rows as before. Nothing is published, the shared position does not move.
    @Test
    void withoutLocalFirstTheDrainerMarksOnceAndDeletes() {
        var off = app(false);
        off.startTracking();
        off.get(store, DAY, 2);
        off.drain();
        String before = storeGeneration();
        Long position = jdbc.queryForObject("SELECT seq FROM availability_cache_cursor WHERE consumer = 'redis'", Long.class);
        jdbc.update("INSERT INTO store_table (store_id, table_number, capacity, status) VALUES (?, 2, 4, 'ACTIVE')", store);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id = ?", Long.class, store)).isPositive();

        off.drain();
        String marked = storeGeneration();
        assertThat(marked).isNotEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id = ?", Long.class, store)).isZero();
        off.drain();
        assertThat(storeGeneration()).isEqualTo(marked);
        assertThat(off.cachedLocally(store, DAY, 2)).isFalse();
        assertThat(jdbc.queryForObject("SELECT seq FROM availability_cache_cursor WHERE consumer = 'redis'", Long.class)).isEqualTo(position);
    }

    // R3 with a Redis that refuses connections and the real DB: an expired copy answers while it is still valid, but
    // once a change has been published and drained the copy is gone and cannot come back as a stale answer.
    @Test
    void anInvalidatedCopyIsNotServedStaleDuringARedisOutage() {
        var at = new MovingClock(NOW.toInstant());
        var meters = new SimpleMeterRegistry();
        try (var down = new RedisEndpoint(resources, "redis://127.0.0.1:1", Duration.ofMillis(150), "")) {
            var app = new AvailabilityCache(down, source, json, jdbc, meters, at, true, PREFIX,
                    0, Duration.ofMillis(100), pool, true, true, Duration.ofSeconds(5), false, Duration.ofSeconds(5));
            app.startTracking();
            app.drain();
            assertThat(app.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(1);

            at.advance(Duration.ofSeconds(2));
            app.drain();
            assertThat(app.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(1);
            assertThat(meters.get("availability.cache.stale.served").counter().count()).isEqualTo(1);
            await().atMost(Duration.ofSeconds(3)).until(() -> meters.find("availability.cache.stale.refresh").counter() != null);

            at.advance(Duration.ofSeconds(2)); // the refreshed copy has expired too
            jdbc.update("INSERT INTO store_table (store_id, table_number, capacity, status) VALUES (?, 2, 4, 'ACTIVE')", store);
            app.drain(); // publishes and evicts while Redis is still down
            assertThat(app.get(store, DAY, 2).slots().getFirst().availableTableCount()).isEqualTo(2);
            assertThat(meters.get("availability.cache.stale.served").counter().count()).isEqualTo(1);
        }
    }

    private static final class MovingClock extends Clock {
        private volatile java.time.Instant now;
        MovingClock(java.time.Instant now) { this.now = now; }
        void advance(Duration by) { now = now.plus(by); }
        @Override public ZoneId getZone() { return ZoneId.of("Asia/Seoul"); }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public java.time.Instant instant() { return now; }
    }

    // Earlier writes (fixtures, other tests) are published and consumed first, so only this test's change is left.
    private void settle(AvailabilityCache a, AvailabilityCache b) {
        await().atMost(Duration.ofSeconds(5)).until(() -> {
            a.drain();
            b.drain();
            return jdbc.queryForObject("""
                    SELECT NOT EXISTS (SELECT 1 FROM availability_cache_invalidation WHERE seq IS NULL)
                        AND (SELECT seq FROM availability_cache_cursor WHERE consumer = 'redis')
                            >= (SELECT coalesce(max(seq), 0) FROM availability_cache_invalidation)
                    """, Boolean.class);
        });
    }

    private String storeGeneration() {
        return redis.use(s -> s.commands().get(PREFIX + "s:" + store + ":*"));
    }
}
