package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJobKind;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.postgresql.PGConnection;
import org.postgresql.PGNotification;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Properties;

// 다른 앱이 저장한 작업의 깨우기 신호(pg_notify)를 받는다 (notification.cluster.enabled).
// Hikari 풀 밖의 전용 연결 1개를 계속 연다. 끊기면 1초 뒤 다시 연결하고, 그동안 놓친 신호는 1초 안전망이 처리한다.
@Slf4j
@Component
public class NotificationJobListener {

    private static final int POLL_MILLIS = 1_000;
    private static final long PING_MILLIS = 10_000; // 조용히 끊긴 연결을 알아채기 위한 확인 주기
    private static final long RECONNECT_MILLIS = 1_000;

    private final NotificationCluster cluster;
    private final NotificationJobWorker worker;
    private final DataSourceProperties dataSource;
    private volatile boolean running;
    private volatile Thread thread;
    private volatile Connection current;

    public NotificationJobListener(NotificationCluster cluster, NotificationJobWorker worker,
                                   DataSourceProperties dataSource) {
        this.cluster = cluster;
        this.worker = worker;
        this.dataSource = dataSource;
    }

    @PostConstruct
    public void start() {
        if (!cluster.enabled()) return;
        running = true;
        thread = Thread.ofPlatform().daemon().name("notification-listen").start(this::loop);
    }

    @PreDestroy
    public void stop() {
        running = false;
        if (thread != null) thread.interrupt();
        closeQuietly(current);
    }

    private void loop() {
        while (running) {
            try (Connection connection = DriverManager.getConnection(dataSource.determineUrl(), properties())) {
                current = connection;
                try (Statement statement = connection.createStatement()) {
                    statement.execute("LISTEN " + NotificationCluster.CHANNEL);
                }
                log.info("알림 깨우기 신호 수신 시작 instanceId={}", cluster.instanceId());
                wakeAll(); // 연결이 없던 동안 저장된 작업
                listen(connection);
            } catch (SQLException | RuntimeException e) {
                if (running) {
                    log.warn("알림 깨우기 신호 연결 끊김, {}ms 뒤 다시 연결: {}", RECONNECT_MILLIS, e.toString());
                }
            } finally {
                current = null;
            }
            sleep();
        }
    }

    // pg_stat_activity에서 이 연결을 알아보게 앱 인스턴스 id를 붙인다 (63자 제한 안)
    static String applicationName(String instanceId) {
        return "ct-listen-" + instanceId;
    }

    private Properties properties() {
        var properties = new Properties();
        if (dataSource.determineUsername() != null) properties.setProperty("user", dataSource.determineUsername());
        if (dataSource.determinePassword() != null) properties.setProperty("password", dataSource.determinePassword());
        properties.setProperty("ApplicationName", applicationName(cluster.instanceId()));
        return properties;
    }

    private void listen(Connection connection) throws SQLException {
        PGConnection pg = connection.unwrap(PGConnection.class);
        long lastPing = System.currentTimeMillis();
        while (running) {
            PGNotification[] notifications = pg.getNotifications(POLL_MILLIS);
            if (notifications != null) {
                for (PGNotification notification : notifications) {
                    wake(notification.getParameter());
                }
            }
            if (System.currentTimeMillis() - lastPing >= PING_MILLIS) {
                try (Statement statement = connection.createStatement()) {
                    statement.setQueryTimeout(5);
                    statement.execute("SELECT 1");
                }
                lastPing = System.currentTimeMillis();
            }
        }
    }

    private void wake(String kind) {
        try {
            worker.wake(NotificationJobKind.valueOf(kind));
        } catch (IllegalArgumentException e) {
            log.warn("알 수 없는 알림 깨우기 신호: {}", kind);
        }
    }

    private void wakeAll() {
        worker.wake(NotificationJobKind.NOTIFY);
        worker.wake(NotificationJobKind.QUEUE); // REFRESH·QUEUE 스레드
    }

    private void sleep() {
        try {
            Thread.sleep(RECONNECT_MILLIS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            running = false;
        }
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) return;
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 종료 중
        }
    }
}
