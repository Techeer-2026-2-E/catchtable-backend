package com.catchtable.metric;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 접속 기록은 별도 쓰기 스레드가 자기 연결로 저장한다. 회원이 커밋돼 있어야 해서 롤백 트랜잭션을 쓰지 않고 직접 지운다
@SpringBootTest
@AutoConfigureMockMvc
class MemberVisitRecordingTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long customerId;
    private Long ownerId;

    @BeforeEach
    void setUp() {
        customerId = insertMember("접속 고객", "CUSTOMER");
        ownerId = insertMember("접속 점주", "OWNER");
    }

    @AfterEach
    void tearDown() {
        jdbcTemplate.update("DELETE FROM member WHERE id IN (?, ?)", customerId, ownerId);
    }

    private Long insertMember(String name, String userType) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES (?, '010-0000-0000', ?)
                RETURNING id""", Long.class, name, userType);
    }

    private int visits(Long memberId) {
        return jdbcTemplate.queryForObject(
                "SELECT count(*) FROM member_daily_visit WHERE member_id = ?", Integer.class, memberId);
    }

    private static void awaitTrue(BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (!condition.getAsBoolean()) {
            assertThat(System.nanoTime()).as("5초 안에 접속 기록이 저장되지 않았다").isLessThan(deadline);
            Thread.sleep(50);
        }
    }

    @Test
    @DisplayName("쓰기 스레드가 큐를 비우면 접속이 남고, 같은 날 여러 번 요청해도 한 번만 남는다")
    void queuedVisitIsStoredOncePerDay() throws Exception {
        mockMvc.perform(get("/api/user/categories").header("X-Member-Id", customerId)).andExpect(status().isOk());
        mockMvc.perform(get("/api/user/categories").header("X-Member-Id", customerId)).andExpect(status().isOk());

        awaitTrue(() -> visits(customerId) == 1);
        Thread.sleep(300);
        assertThat(visits(customerId)).isEqualTo(1);
    }

    @Test
    @DisplayName("점주, 잘못된 헤더, 점주 API 경로는 접속으로 남기지 않는다")
    void nonCustomerRequestsAreNotRecorded() throws Exception {
        mockMvc.perform(get("/api/user/categories").header("X-Member-Id", ownerId)).andExpect(status().isOk());
        mockMvc.perform(get("/api/user/categories").header("X-Member-Id", "abc")).andExpect(status().isOk());
        mockMvc.perform(get("/api/owner/stores/0/menus").header("X-Member-Id", customerId));
        assertThat(visits(customerId)).isZero();

        // 큐는 순서대로 비워지므로 마지막 고객 요청이 저장되면 앞의 요청도 처리가 끝난 것이다
        mockMvc.perform(get("/api/user/categories").header("X-Member-Id", customerId)).andExpect(status().isOk());
        awaitTrue(() -> visits(customerId) == 1);
        assertThat(visits(ownerId)).isZero();
    }
}
