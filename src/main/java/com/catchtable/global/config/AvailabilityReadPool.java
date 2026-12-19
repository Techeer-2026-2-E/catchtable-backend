package com.catchtable.global.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.autoconfigure.flyway.FlywayDataSource;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.SimpleDriverDataSource;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import javax.sql.DataSource;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 예약 가능 시간 계산 전용 조회 풀(work-log/2026-12-18-availability-read-pool.md).
 * 켜면 spring.datasource.hikari의 총 연결 수를 쓰기 풀과 조회 풀로 나누고, {@link #read} 안의 연결만 조회 풀에서 빌린다.
 * 꺼져 있으면 빈을 하나도 만들지 않아 Boot 자동 구성의 단일 풀 그대로이고 {@link #read}는 그냥 호출한다.
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "availability.read-pool.enabled", havingValue = "true")
public class AvailabilityReadPool {
    public static final String WRITE_POOL = "catchtable-write";
    public static final String READ_POOL = "catchtable-read";
    private static final int HIKARI_DEFAULT_SIZE = 10;
    private static final ThreadLocal<Boolean> READING = new ThreadLocal<>();

    // 트랜잭션이 시작되기 전에 감싸야 한다. 연결은 트랜잭션 시작 때 빌리고 끝까지 같은 연결을 쓴다.
    public static <T> T read(Supplier<T> call) {
        if (READING.get() != null) return call.get();
        READING.set(Boolean.TRUE);
        try {
            return call.get();
        } finally {
            READING.remove();
        }
    }

    // 0이면 총 연결의 1/3(최소 1). 배포 12개는 쓰기 8 + 조회 4, 대당 4개인 3대 구성은 쓰기 3 + 조회 1.
    static int readSize(int total, int configured) {
        if (configured < 0) throw new IllegalArgumentException("availability.read-pool.size must be 0 (derive) or positive");
        int read = configured > 0 ? configured : Math.max(1, total / 3);
        if (read >= total)
            throw new IllegalArgumentException("Read pool " + read + " leaves no write connection out of " + total);
        return read;
    }

    @Bean
    HikariDataSource writeDataSource(DataSourceProperties properties, Environment env,
                                     @Value("${availability.read-pool.size:0}") int size) {
        HikariDataSource pool = pool(properties, env, WRITE_POOL);
        int total = total(pool);
        pool.setMaximumPoolSize(total - readSize(total, size));
        return pool;
    }

    @Bean
    HikariDataSource readDataSource(DataSourceProperties properties, Environment env,
                                    @Value("${availability.read-pool.size:0}") int size) {
        HikariDataSource pool = pool(properties, env, READ_POOL);
        pool.setMaximumPoolSize(readSize(total(pool), size));
        return pool;
    }

    // JPA·JdbcTemplate·트랜잭션 매니저가 쓰는 하나의 DataSource. read() 밖에서는 쓰기 풀이다.
    @Bean
    @Primary
    Routing dataSource(@Qualifier("writeDataSource") HikariDataSource write,
                       @Qualifier("readDataSource") HikariDataSource read) {
        return new Routing(write, read);
    }

    // 기존과 같은 Flyway 전용 연결(풀 아님, statement_timeout 없음). 라우팅 DataSource에서는 Boot가 연결 정보를 꺼내지 못한다.
    @Bean
    @FlywayDataSource
    DataSource flywayDataSource(DataSourceProperties properties) {
        return properties.initializeDataSourceBuilder().type(SimpleDriverDataSource.class).build();
    }

    // Boot 자동 구성과 같은 값(URL·계정·spring.datasource.hikari.*)으로 만든다. connection-init-sql도 두 풀에 같이 걸린다.
    private static HikariDataSource pool(DataSourceProperties properties, Environment env, String name) {
        HikariDataSource pool = properties.initializeDataSourceBuilder().type(HikariDataSource.class).build();
        Binder.get(env).bind("spring.datasource.hikari", Bindable.ofInstance(pool));
        pool.setPoolName(name);
        return pool;
    }

    private static int total(HikariDataSource pool) {
        return pool.getMaximumPoolSize() > 0 ? pool.getMaximumPoolSize() : HIKARI_DEFAULT_SIZE;
    }

    public static final class Routing extends AbstractRoutingDataSource {
        private final HikariDataSource read;

        public Routing(HikariDataSource write, HikariDataSource read) {
            this.read = read;
            setDefaultTargetDataSource(write);
            setTargetDataSources(Map.of(READ_POOL, read));
        }

        public HikariDataSource readPool() {
            return read;
        }

        @Override
        protected Object determineCurrentLookupKey() {
            return READING.get() != null ? READ_POOL : null;
        }
    }
}
