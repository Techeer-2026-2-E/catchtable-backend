package com.catchtable.global.config;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;

// 스위치가 꺼져 있으면 Boot 자동 구성의 단일 풀 그대로이고, 조회 구간도 같은 풀을 쓴다.
@SpringBootTest
class AvailabilityReadPoolOffTest {
    @Autowired DataSource dataSource;
    @Autowired ApplicationContext context;
    @Autowired JdbcTemplate jdbc;

    @Test void offKeepsTheSingleAutoConfiguredPool() {
        assertThat(dataSource).isInstanceOf(HikariDataSource.class);
        assertThat(context.getBeansOfType(DataSource.class)).hasSize(1);
        assertThat(context.getBeansOfType(AvailabilityReadPool.class)).isEmpty();
        var pool = (HikariDataSource) dataSource;
        assertThat(AvailabilityReadPool.read(() -> jdbc.queryForObject("SELECT 1", Integer.class))).isEqualTo(1);
        assertThat(pool.getHikariPoolMXBean().getTotalConnections()).isPositive();
    }
}
