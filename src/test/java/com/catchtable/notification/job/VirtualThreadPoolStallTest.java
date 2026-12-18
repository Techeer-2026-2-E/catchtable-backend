package com.catchtable.notification.job;

import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.notification.repository.SseEmitterRepository;
import com.catchtable.notification.service.NotificationService;
import com.catchtable.waiting.repository.ReceiptWorkRepository;
import com.catchtable.waiting.service.ReceiptRegistration;
import com.catchtable.waiting.service.WaitingDispatch;
import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import jakarta.servlet.ServletOutputStream;
import jakarta.servlet.WriteListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// 측정(w-all, 1app-spread10s r2·r3)의 연결 풀 멈춤 재현. 접수를 켜면 요청 스레드가 가상 스레드다.
// JDK 21에서 모니터(synchronized) 안의 가상 스레드가 풀 연결을 기다리거나 모니터 진입을 기다리면 캐리어가 묶인다.
// 캐리어가 모두 묶이면 연결을 쥔 가상 스레드가 DB 응답을 받고도 돌지 못해 연결을 돌려주지 못한다.
// 여기서는 연결 2개를 가상 스레드가 쥐고 DB에서 0.3초 쉬는 동안, 캐리어보다 많은 가상 스레드가 각 경로를 탄다.
// 멈추면 쥔 쪽은 풀 대기 시간(2초)이 지나 묶인 스레드가 포기한 뒤에야 끝난다.
@SpringBootTest
class VirtualThreadPoolStallTest {
    private static final int CROWD = Integer.getInteger("jdk.virtualThreadScheduler.parallelism",
            Runtime.getRuntime().availableProcessors()) + 2;
    private static final Duration POOL_WAIT = Duration.ofSeconds(2);

    @Autowired DataSourceProperties dataSource; // 스키마는 공용 테스트 컨텍스트가 이미 올렸다
    @Autowired NotificationJobRepository jobs;

    private HikariDataSource pool;
    private JdbcTemplate jdbc;
    private TransactionTemplate tx;

    @BeforeEach
    void smallPool() {
        pool = new HikariDataSource();
        pool.setJdbcUrl(dataSource.getUrl());
        pool.setUsername(dataSource.getUsername());
        pool.setPassword(dataSource.getPassword());
        pool.setMaximumPoolSize(2);
        pool.setConnectionTimeout(POOL_WAIT.toMillis());
        jdbc = new JdbcTemplate(pool);
        tx = new TransactionTemplate(new DataSourceTransactionManager(pool));
    }

    @AfterEach
    void closePool() {
        pool.close();
    }

    // 발급 스케줄러와 즉시 발급 요청이 함께 타는 reconcile은 모니터 안에서 접수 대기 매장을 DB로 훑었다
    @Test
    @SuppressWarnings("unchecked")
    void dispatchReconcileDoesNotStallThePool() throws Exception {
        var commands = (RedisCommands<String, String>) mock(RedisCommands.class);
        var session = new RedisEndpoint.Session(UUID.randomUUID(), commands);
        var redis = mock(RedisEndpoint.class);
        when(redis.use(any())).thenAnswer(call -> call.<Function<RedisEndpoint.Session, Object>>getArgument(0).apply(session));
        var dispatch = new WaitingDispatch(redis, new ReceiptWorkRepository(jdbc), mock(ReceiptRegistration.class),
                new SimpleMeterRegistry(), true, true, 16, 1); // 1ms: 부를 때마다 훑는다

        assertThat(holdersFinishWhile(dispatch::tick)).isLessThan(Duration.ofMillis(1500));
    }

    // N1: SSE 구독 준비 콜백은 SSE 출력 모니터 안에서 돈다. 거기서 연결 행을 바로 쓰면 묶인다
    @Test
    void subscriptionReadyDoesNotStallThePool() throws Exception {
        var connections = new SseEmitterRepository();
        String instance = "stall-" + UUID.randomUUID().toString().substring(0, 8);
        var cluster = new NotificationCluster(true, instance, jdbc, tx, connections, jobs);
        var service = new NotificationService(connections, cluster, mock(NotificationReplayer.class));
        long base = 9_000_000_000L + (System.nanoTime() & 0xFFFFFF) * 1000;
        var next = new java.util.concurrent.atomic.AtomicLong(base);
        cluster.start();
        try {
            Duration held = holdersFinishWhile(() -> {
                long member = next.getAndIncrement();
                var output = new SseServletOutput(new ReadySocket(), Duration.ofSeconds(1));
                output.arm(() -> service.subscribe(member), () -> { });
                try {
                    output.onWritePossible(); // 실제 컨테이너처럼 모니터를 잡고 구독 준비 콜백을 부른다
                } catch (java.io.IOException e) {
                    throw new IllegalStateException(e);
                }
            });
            assertThat(held).isLessThan(Duration.ofMillis(1500));
            // 등록은 갱신 스레드가 모아서 한다. 빠지지 않는다
            await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                    "select count(*) from notification_connection where instance_id = ?", Integer.class, instance) == CROWD);
        } finally {
            cluster.shutdown(); // 이 인스턴스 행도 지운다
        }
    }

    // 가상 스레드 2개가 TX로 연결 2개를 쥐고 DB에서 0.3초 쉬는 사이 work를 가상 스레드 CROWD개로 돌린다.
    // 쥔 쪽이 끝나기까지 걸린 시간을 돌려준다. work의 예외는 그대로 던진다
    private Duration holdersFinishWhile(Runnable work) throws Exception {
        var holding = new CountDownLatch(2);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var holders = new ArrayList<Future<?>>();
            for (int i = 0; i < 2; i++) {
                holders.add(threads.submit(() -> tx.executeWithoutResult(status -> {
                    holding.countDown();
                    jdbc.execute("select pg_sleep(0.3)");
                })));
            }
            assertThat(holding.await(5, TimeUnit.SECONDS)).isTrue();
            long started = System.nanoTime();
            var crowd = new ArrayList<Future<?>>();
            for (int i = 0; i < CROWD; i++) crowd.add(threads.submit(work));
            for (var holder : holders) holder.get(30, TimeUnit.SECONDS);
            Duration held = Duration.ofNanos(System.nanoTime() - started);
            for (var each : crowd) each.get(30, TimeUnit.SECONDS);
            return held;
        }
    }

    private static final class ReadySocket extends ServletOutputStream {
        @Override public boolean isReady() { return true; }
        @Override public void setWriteListener(WriteListener listener) { }
        @Override public void write(int b) { }
    }
}
