package com.catchtable.global.config;

import com.catchtable.store.service.StorePopularityService;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class StatementTimeoutTest {
    @Autowired JdbcTemplate jdbc;
    @Autowired DataSource pool;
    @Autowired Flyway flyway;
    @Autowired TransactionTemplate transactions;
    @Autowired StorePopularityService popularity;

    @Test void everyAppPoolConnectionCarriesTheSafetyNet() {
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
    }

    @Test void runawayStatementIsCancelledByTheServer() {
        // The pool value applies per session; tighten it inside one transaction to observe the cancel quickly.
        assertThatThrownBy(() -> transactions.executeWithoutResult(status -> {
            jdbc.execute("SET LOCAL statement_timeout = '50ms'");
            jdbc.execute("SELECT pg_sleep(1)");
        })).hasStackTraceContaining("canceling statement due to statement timeout");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
    }

    @Test void migrationsUseTheirOwnConnectionWithoutTheLimit() throws Exception {
        var migrations = flyway.getConfiguration().getDataSource();
        assertThat(migrations).isNotSameAs(pool);
        try (var connection = migrations.getConnection(); var query = connection.createStatement();
             var rows = query.executeQuery("SHOW statement_timeout")) {
            rows.next();
            assertThat(rows.getString(1)).isEqualTo("0");
        }
    }

    @Test void popularityRefreshAlonePermitsALongerAggregate() {
        String inside = transactions.execute(status -> {
            popularity.refresh();
            String value = jdbc.queryForObject("SHOW statement_timeout", String.class);
            status.setRollbackOnly();
            return value;
        });
        assertThat(inside).isEqualTo("5min");
        assertThat(jdbc.queryForObject("SHOW statement_timeout", String.class)).isEqualTo("30s");
    }
}
