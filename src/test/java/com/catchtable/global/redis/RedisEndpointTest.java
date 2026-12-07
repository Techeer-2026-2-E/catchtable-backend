package com.catchtable.global.redis;

import io.lettuce.core.RedisException;
import io.lettuce.core.resource.ClientResources;
import io.lettuce.core.resource.DefaultClientResources;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.net.ServerSocket;
import java.time.Duration;
import java.util.ArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 마지막 테스트는 실제 Redis(REDIS_HOST·REDIS_PORT, DB 14)를 쓴다. CI는 Redis 서비스를 함께 띄운다.
class RedisEndpointTest {
    private static ClientResources resources;

    @BeforeAll static void start() { resources = DefaultClientResources.builder().ioThreadPoolSize(1).computationThreadPoolSize(1).build(); }
    @AfterAll static void stop() { resources.shutdown(); }

    @Test void retryGapDoublesFromFirstGapUpToTheCap() {
        assertThat(java.util.stream.IntStream.of(1, 2, 3, 4, 5, 64).mapToLong(RedisEndpoint::retryDelayMillis).toArray())
                .containsExactly(250, 500, 1000, 2000, 2000, 2000);
    }

    @Test void refusedConnectionsBackOffAndFailFastWhileWaiting() throws Exception {
        int closed;
        try (var socket = new ServerSocket(0)) { closed = socket.getLocalPort(); }
        try (var redis = new RedisEndpoint(resources, "redis://127.0.0.1:" + closed, Duration.ofMillis(100), "")) {
            assertFailure(redis, "unavailable");
            assertFailure(redis, "cooling down");
            Thread.sleep(300);
            assertFailure(redis, "unavailable"); // second failure: next gap is 500ms
            Thread.sleep(300);
            assertFailure(redis, "cooling down");
            Thread.sleep(300);
            assertFailure(redis, "unavailable");
        }
    }

    @Test void onlyOneCallerWaitsForAProbeDuringAnOutage() throws Exception {
        // The kernel completes the TCP handshake but nothing answers, so each connection attempt takes the full timeout.
        try (var silent = new ServerSocket(0, 50);
             var redis = new RedisEndpoint(resources, "redis://127.0.0.1:" + silent.getLocalPort(), Duration.ofMillis(400), "");
             var callers = Executors.newSingleThreadExecutor()) {
            assertFailure(redis, "unavailable");
            Thread.sleep(300);
            var probe = callers.submit(() -> redis.use(s -> s.commands().ping()));
            Thread.sleep(100);
            long start = System.nanoTime();
            assertFailure(redis, "cooling down");
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start)).isLessThan(100);
            assertThatThrownBy(() -> probe.get(3, TimeUnit.SECONDS)).hasCauseInstanceOf(RedisException.class);
        }
    }

    @Test void healthyFirstConnectionIsSharedAndOnlyASuccessfulCommandResetsTheGap() throws Exception {
        String uri = "redis://" + System.getenv().getOrDefault("REDIS_HOST", "localhost") + ":"
                + System.getenv().getOrDefault("REDIS_PORT", "6379") + "/14";
        try (var redis = new RedisEndpoint(resources, uri, Duration.ofMillis(300), "");
             var callers = Executors.newFixedThreadPool(8)) {
            var pings = new ArrayList<java.util.concurrent.Future<String>>();
            for (int i = 0; i < 8; i++) pings.add(callers.submit(() -> redis.use(s -> s.commands().ping())));
            for (var ping : pings) assertThat(ping.get(3, TimeUnit.SECONDS)).isEqualTo("PONG");

            assertFailure(redis, s -> { throw new RedisException("boom"); }, "boom");
            assertFailure(redis, "cooling down");
            Thread.sleep(300);
            // Reconnecting succeeds but the command fails again, so the gap still grows to 500ms.
            assertFailure(redis, s -> { throw new RedisException("boom"); }, "boom");
            Thread.sleep(300);
            assertFailure(redis, "cooling down");
            Thread.sleep(300);
            assertThat(ping(redis)).isEqualTo("PONG");

            assertFailure(redis, s -> { throw new RedisException("boom"); }, "boom");
            Thread.sleep(300); // reset: back to the first 250ms gap
            assertThat(ping(redis)).isEqualTo("PONG");
        }
    }

    @Test void aSuccessFromAnAbandonedSessionDoesNotClearANewerFailure() throws Exception {
        String uri = "redis://" + System.getenv().getOrDefault("REDIS_HOST", "localhost") + ":"
                + System.getenv().getOrDefault("REDIS_PORT", "6379") + "/14";
        try (var redis = new RedisEndpoint(resources, uri, Duration.ofMillis(300), "");
             var callers = Executors.newSingleThreadExecutor()) {
            assertThat(ping(redis)).isEqualTo("PONG");
            var started = new java.util.concurrent.CountDownLatch(1);
            var release = new java.util.concurrent.CountDownLatch(1);
            // The command completes first; its caller is only slow to return, as in the race window.
            var slow = callers.submit(() -> redis.use(s -> {
                String pong = s.commands().ping();
                started.countDown();
                try { release.await(3, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                return pong;
            }));
            assertThat(started.await(3, TimeUnit.SECONDS)).isTrue();
            assertFailure(redis, s -> { throw new RedisException("boom"); }, "boom"); // drops the shared session
            release.countDown();
            assertThat(slow.get(3, TimeUnit.SECONDS)).isEqualTo("PONG");
            assertThat(redis.failures()).isEqualTo(1);
        }
    }

    private static String ping(RedisEndpoint redis) {
        return redis.use(s -> s.commands().ping());
    }

    private static void assertFailure(RedisEndpoint redis, String message) {
        assertFailure(redis, s -> s.commands().ping(), message);
    }

    private static void assertFailure(RedisEndpoint redis, java.util.function.Function<RedisEndpoint.Session, ?> operation, String message) {
        assertThatThrownBy(() -> redis.use(operation)).isInstanceOf(RedisException.class).hasMessageContaining(message);
    }
}
