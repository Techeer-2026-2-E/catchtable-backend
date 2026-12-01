package com.catchtable.metric;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 키워드 검색 기록. 실제 PostgreSQL에 Flyway 스키마로 실행하고 각 테스트는 롤백된다. 접속 기록은 MemberVisitRecordingTest
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class BusinessMetricRecordingTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private Long ownerId;

    @BeforeEach
    void setUp() {
        ownerId = insertMember("점주", "OWNER");
        jdbcTemplate.update("""
                INSERT INTO store (owner_id, name, category, address, waiting_available,
                                   reservation_duration_minutes, reservation_slot_minutes, arrival_grace_minutes)
                VALUES (?, '메트릭 청담', 'WESTERN', '서울 강남구', TRUE, 120, 30, 10)""", ownerId);
    }

    private Long insertMember(String name, String userType) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES (?, '010-0000-0000', ?)
                RETURNING id""", Long.class, name, userType);
    }

    private int searchLogs() {
        return jdbcTemplate.queryForObject("SELECT count(*) FROM store_search_log", Integer.class);
    }

    @Test
    @DisplayName("키워드 검색은 첫 페이지만 결과 수와 함께 남긴다")
    void keywordSearchIsRecordedOnFirstPage() throws Exception {
        mockMvc.perform(get("/api/user/stores").param("keyword", "청담")).andExpect(status().isOk());
        mockMvc.perform(get("/api/user/stores").param("keyword", "없는가게")).andExpect(status().isOk());
        mockMvc.perform(get("/api/user/stores").param("keyword", "청담").param("page", "1"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/user/stores")).andExpect(status().isOk());

        assertThat(searchLogs()).isEqualTo(2);
        Map<String, Object> zero = jdbcTemplate.queryForMap(
                "SELECT result_count, filtered FROM store_search_log WHERE keyword = '없는가게'");
        assertThat(zero).containsEntry("result_count", 0).containsEntry("filtered", false);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT result_count FROM store_search_log WHERE keyword = '청담'", Integer.class)).isEqualTo(1);
    }

    @Test
    @DisplayName("카테고리나 인원 조건이 함께 걸린 검색은 filtered로 남긴다")
    void filteredSearchIsMarked() throws Exception {
        mockMvc.perform(get("/api/user/stores").param("keyword", "청담").param("category", "KOREAN"))
                .andExpect(status().isOk());

        assertThat(jdbcTemplate.queryForObject(
                "SELECT filtered FROM store_search_log WHERE keyword = '청담'", Boolean.class)).isTrue();
    }
}
