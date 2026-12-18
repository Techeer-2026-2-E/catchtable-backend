package com.catchtable.global.config;

import com.catchtable.payment.PaymentTestData;
import com.catchtable.reservation.dto.AvailabilityResponse;
import com.catchtable.reservation.dto.CreateReservationRequest;
import com.catchtable.reservation.service.AvailabilityCache;
import com.catchtable.reservation.service.ReservationService;
import com.zaxxer.hikari.HikariDataSource;
import io.micrometer.core.instrument.MeterRegistry;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 총 6개를 쓰기 4 + 조회 2로 나눈다(기본 1/3). 배포 12개는 8 + 4.
@SpringBootTest(properties = {"availability.read-pool.enabled=true", "spring.datasource.hikari.maximum-pool-size=6"})
class AvailabilityReadPoolTest {
    @Autowired DataSource dataSource;
    @Autowired @Qualifier("writeDataSource") HikariDataSource write;
    @Autowired @Qualifier("readDataSource") HikariDataSource read;
    @Autowired JdbcTemplate jdbc;
    @Autowired Flyway flyway;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MeterRegistry meters;
    @Autowired AvailabilityCache cache;
    @Autowired ReservationService reservations;

    @Test void sizesFollowTheTotal() {
        assertThat(AvailabilityReadPool.readSize(12, 0)).isEqualTo(4);
        assertThat(AvailabilityReadPool.readSize(4, 0)).isEqualTo(1);
        assertThat(AvailabilityReadPool.readSize(12, 3)).isEqualTo(3);
        assertThatThrownBy(() -> AvailabilityReadPool.readSize(4, 4)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AvailabilityReadPool.readSize(1, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> AvailabilityReadPool.readSize(12, -1)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test void poolsSplitTheTotalAndKeepTheSessionSafetyNet() throws Exception {
        assertThat(dataSource).isInstanceOf(AvailabilityReadPool.Routing.class);
        assertThat(write.getPoolName()).isEqualTo(AvailabilityReadPool.WRITE_POOL);
        assertThat(read.getPoolName()).isEqualTo(AvailabilityReadPool.READ_POOL);
        assertThat(write.getMaximumPoolSize()).isEqualTo(4);
        assertThat(read.getMaximumPoolSize()).isEqualTo(2);
        for (HikariDataSource pool : List.of(write, read)) {
            try (Connection connection = pool.getConnection()) {
                assertThat(setting(connection, "statement_timeout")).isEqualTo("30s");
            }
        }
        var migrations = flyway.getConfiguration().getDataSource();
        assertThat(migrations).isNotSameAs(dataSource).isNotInstanceOf(HikariDataSource.class);
        try (Connection connection = migrations.getConnection()) {
            assertThat(setting(connection, "statement_timeout")).isEqualTo("0");
        }
    }

    @Test void onlyTheReadScopeBorrowsFromTheReadPoolWithTheSameTransactionSettings() {
        var snapshot = new TransactionTemplate(transactions);
        snapshot.setReadOnly(true);
        snapshot.setIsolationLevel(Isolation.REPEATABLE_READ.value());
        String isolation = AvailabilityReadPool.read(() -> snapshot.execute(status -> {
            assertThat(read.getHikariPoolMXBean().getActiveConnections()).isEqualTo(1);
            assertThat(jdbc.queryForObject("SHOW transaction_read_only", String.class)).isEqualTo("on");
            assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
            return jdbc.queryForObject("SHOW transaction_isolation", String.class);
        }));
        assertThat(isolation).isEqualTo("repeatable read");
        snapshot.executeWithoutResult(status ->
                assertThat(read.getHikariPoolMXBean().getActiveConnections()).isZero());
    }

    @Test void metricsAreSeparatedByPoolName() throws Exception {
        try (Connection ignored = read.getConnection(); Connection alsoIgnored = write.getConnection()) {
            assertThat(meters.get("hikaricp.connections.max").tag("pool", AvailabilityReadPool.READ_POOL).gauge().value()).isEqualTo(2);
            assertThat(meters.get("hikaricp.connections.max").tag("pool", AvailabilityReadPool.WRITE_POOL).gauge().value()).isEqualTo(4);
            assertThat(meters.get("hikaricp.connections.active").tag("pool", AvailabilityReadPool.READ_POOL).gauge().value()).isGreaterThanOrEqualTo(1);
        }
    }

    @Test @Timeout(30)
    void availabilityWaitsOnTheReadPoolWhileAHoldStillSucceeds() throws Exception {
        var data = new PaymentTestData(jdbc);
        Long owner = data.member("OWNER");
        Long customer = data.member("CUSTOMER");
        Long store = data.store(owner);
        jdbc.update("INSERT INTO business_hour (store_id, day_of_week, open_time, closing_time) "
                + "SELECT ?, day, '08:00', '22:00' FROM generate_series(1, 7) AS day", store);
        OffsetDateTime startAt = OffsetDateTime.now(ZoneOffset.ofHours(9)).plusDays(7)
                .withHour(10).withMinute(0).withSecond(0).withNano(0);
        CompletableFuture<AvailabilityResponse> availability = null;
        try {
            try (Connection first = read.getConnection(); Connection second = read.getConnection()) {
                availability = CompletableFuture.supplyAsync(() -> cache.get(store, startAt.toLocalDate(), 2));
                long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (read.getHikariPoolMXBean().getThreadsAwaitingConnection() == 0 && System.nanoTime() < limit)
                    Thread.sleep(5);
                assertThat(read.getHikariPoolMXBean().getThreadsAwaitingConnection()).isEqualTo(1);

                var hold = reservations.createHold(customer, new CreateReservationRequest(store, startAt, 2));

                assertThat(hold.holdId()).isNotNull();
                assertThat(availability).isNotDone();
            }
            var tenAm = availability.get(10, TimeUnit.SECONDS).slots().stream()
                    .filter(slot -> slot.reservationStartAt().isEqual(startAt)).findFirst().orElseThrow();
            assertThat(tenAm.availableTableCount()).isZero();
        } finally {
            if (availability != null) availability.cancel(true);
            jdbc.update("DELETE FROM business_hour WHERE store_id = ?", store);
            data.deleteStore(store, List.of(owner, customer));
        }
    }

    private static String setting(Connection connection, String name) throws Exception {
        try (var query = connection.createStatement(); var rows = query.executeQuery("SHOW " + name)) {
            rows.next();
            return rows.getString(1);
        }
    }
}
