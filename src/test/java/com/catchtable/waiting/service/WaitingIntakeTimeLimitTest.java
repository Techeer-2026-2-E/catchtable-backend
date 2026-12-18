package com.catchtable.waiting.service;

import com.catchtable.global.exception.ErrorCode;
import com.catchtable.waiting.dto.WaitingBatchItem;
import com.catchtable.waiting.dto.WaitingLane;
import com.catchtable.waiting.repository.WaitingBatchRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 시간 한도를 켜면 세 접수 경로(단건, 묶음 행별, 묶음 함수)가 모두 LEAST(capacity,time_limit)로 막고,
// 이미 받은 접수는 그대로 인정·발급된다.
@SpringBootTest(properties = {
        "waiting.intake.time-limit.enabled=true",
        "waiting.intake.time-limit.max-wait=2s",
        "waiting.intake.time-limit.refresh-ms=3600000"})
@AutoConfigureMockMvc
@DirtiesContext
@Import(WaitingIntakeTimeLimitTest.TimeConfig.class)
class WaitingIntakeTimeLimitTest {
    @TestConfiguration
    static class TimeConfig {
        @Bean @Primary WaitingIntakeLimitTest.MutableClock testClock() {
            var clock = new WaitingIntakeLimitTest.MutableClock();
            clock.now = DispatchFixture.AFTERNOON;
            return clock;
        }
    }

    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired WaitingIntakeLimitTest.MutableClock clock;
    @Autowired WaitingIntakeLimit limits;
    @Autowired WaitingBatchWriter writer;
    @Autowired WaitingBatchRepository batches;
    @Autowired ReceiptRegistration registration;
    @Autowired MeterRegistry meters;
    DispatchFixture fixture;

    @AfterEach
    void clean() {
        fixture.clean();
    }

    ResultActions apply(long member, String key) throws Exception {
        return mvc.perform(post("/api/user/waitings").header("X-Member-Id", member).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"storeId\":" + fixture.store + ",\"partyCount\":2}"));
    }

    double rejected(String limit) {
        return meters.counter("waiting.intake.rejected", "limit", limit).count();
    }

    @Test
    void allAdmissionPathsShareTheTimeBoundWhileAcceptedReceiptsKeepGoing() throws Exception {
        fixture = new DispatchFixture(jdbc, mvc, json);
        fixture.create(8);
        var m = fixture.members;
        var day = LocalDate.now(clock);
        for (int i = 0; i < 3; i++) apply(m.get(i), "first-" + i).andExpect(status().isAccepted());

        // 0.5건/초로 빠지는 레인: 2초 안에 처리할 수 있는 1건이 한도. 대기 3건이라 신규는 막힌다.
        limits.refresh();
        clock.advance(2000);
        jdbc.update("UPDATE waiting_intake_day SET last_sequence=last_sequence+1 WHERE store_id=?", fixture.store);
        limits.refresh();
        assertThat(jdbc.queryForObject("SELECT time_limit FROM waiting_intake_day WHERE store_id=?", Integer.class, fixture.store)).isOne();
        double time = rejected("time");

        // 단건 경로: 429와 남은 시간 기준 Retry-After = ceil((3-1+1)/0.5) = 6
        apply(m.get(3), "late").andExpect(status().isTooManyRequests()).andExpect(header().string("Retry-After", "6"));
        // 이미 받은 접수는 새 키로 와도 원래 대기표로 인정된다.
        apply(m.get(1), "again").andExpect(status().isOk());

        // 묶음 행별 경로
        var decisions = writer.write(fixture.store, List.of(
                new WaitingBatchItem(new WaitingBatchItem.Key(m.get(4), "batch-a"), 2),
                new WaitingBatchItem(new WaitingBatchItem.Key(m.get(0), "batch-b"), 2))).orElseThrow();
        assertThat(decisions.get(0).error()).isEqualTo(ErrorCode.WAITING_INTAKE_FULL);
        assertThat(decisions.get(0).failure()).isInstanceOf(WaitingIntakeLimit.Full.class);
        assertThat(decisions.get(1).receipt().created()).isFalse();

        // 묶음 함수 경로(append_fresh_waiting_receipts)
        var at = OffsetDateTime.now(clock);
        assertThat(batches.issueFresh(fixture.store, day, at, List.of(
                new WaitingBatchItem(new WaitingBatchItem.Key(m.get(5), "fresh-a"), 2),
                new WaitingBatchItem(new WaitingBatchItem.Key(m.get(6), "fresh-b"), 2)),
                List.of(UUID.randomUUID(), UUID.randomUUID()))).isEmpty();
        assertThat(rejected("time")).isEqualTo(time + 2);

        // 발급 워커는 한도를 보지 않는다: 맨 앞 접수는 그대로 번호를 받는다.
        var lane = new WaitingLane(fixture.store, day);
        assertThat(registration.complete(registration.claimPrefix(lane, null, 1).orElseThrow())).isTrue();
        assertThat(jdbc.queryForObject("SELECT pending_count FROM waiting_intake_day WHERE store_id=?", Integer.class, fixture.store)).isEqualTo(2);

        // 고정 한도에 닿으면 capacity로 센다(한도 3으로 낮추고 시간 한도는 지운다).
        jdbc.update("UPDATE waiting_intake_day SET capacity=3,time_limit=NULL WHERE store_id=?", fixture.store);
        apply(m.get(7), "cap-1").andExpect(status().isAccepted());
        double capacity = rejected("capacity");
        apply(m.get(3), "cap-2").andExpect(status().isTooManyRequests());
        assertThat(rejected("capacity")).isEqualTo(capacity + 1);
    }
}
