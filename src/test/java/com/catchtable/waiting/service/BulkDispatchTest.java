package com.catchtable.waiting.service;

import com.catchtable.waiting.repository.WaitingBatchRepository;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.web.servlet.MockMvc;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 묶음 발급을 켜고 quantum보다 많은 대기표를 워커가 발급한다. 묶음 경계를 넘어도 접수 순서·유실·중복이 없어야 한다.
@SpringBootTest(properties = {
        "waiting.dispatch.enabled=true",
        "waiting.dispatch.immediate=false",
        "waiting.dispatch.uri=redis://127.0.0.1:1/14",
        "waiting.dispatch.bulk.enabled=true",
        "waiting.dispatch.quantum=64"})
@AutoConfigureMockMvc
@DirtiesContext
@Import(DispatchFixture.TimeConfig.class)
class BulkDispatchTest {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @SpyBean WaitingBatchRepository batches;
    DispatchFixture fixture;

    @AfterEach
    void clean() {
        fixture.clean();
    }

    @Test
    void numbersFollowIntakeOrderAcrossBulkBatches() throws Exception {
        fixture = new DispatchFixture(jdbc, mvc, json);
        fixture.create(70);
        jdbc.update("UPDATE waiting_intake_day SET capacity=100 WHERE store_id=?", fixture.store);
        List<String> receipts = new ArrayList<>();
        for (long member : fixture.members) {
            receipts.add(fixture.receiptId(fixture.apply(member, status().isAccepted())));
        }
        fixture.awaitNumbersInIntakeOrder(receipts);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waiting WHERE store_id=?", Integer.class, fixture.store)).isEqualTo(70);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM waiting_event e JOIN waiting w ON w.id=e.waiting_id "
                + "WHERE w.store_id=? AND e.event_type='REGISTERED'", Integer.class, fixture.store)).isEqualTo(70);
        verify(batches, atLeastOnce()).insertWaitings(anyLong(), any(), anyList(), anyList(), anyInt());
    }
}
