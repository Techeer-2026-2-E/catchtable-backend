package com.catchtable.metric;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class BusinessMetricRecorderTest {

    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-01T15:30:00Z"), ZoneId.of("Asia/Seoul"));
    private final SimpleMeterRegistry metrics = new SimpleMeterRegistry();

    private BusinessMetricRecorder recorder(int capacity) {
        return new BusinessMetricRecorder(jdbc, clock, metrics, capacity, 100, false);
    }

    private double dropped() {
        return metrics.counter("business.metric.visits.dropped").count();
    }

    @Test
    @DisplayName("요청 스레드는 큐에 넣기만 하고, 큐를 비울 때 한 번에 쓴다")
    void visitIsWrittenWhenQueueIsDrained() {
        var recorder = recorder(10);
        recorder.recordVisit(1L);
        recorder.recordVisit(2L);
        verify(jdbc, never()).batchUpdate(anyString(), anyList());

        recorder.writeQueued();

        verify(jdbc).batchUpdate(anyString(), argThat((List<Object[]> rows) -> rows.size() == 2));
    }

    @Test
    @DisplayName("같은 서울 날짜의 두 번째 접속은 큐에 넣지 않는다")
    void secondVisitOnSameDayIsSkipped() {
        var recorder = recorder(10);
        recorder.recordVisit(1L);
        recorder.recordVisit(1L);
        recorder.writeQueued();

        verify(jdbc).batchUpdate(anyString(), argThat((List<Object[]> rows) -> rows.size() == 1));
    }

    @Test
    @DisplayName("큐가 가득 차면 기록만 버리고 수를 센다. 버린 고객은 다음 요청에서 다시 기록된다")
    void fullQueueDropsVisitAndCountsIt() {
        var recorder = recorder(1);
        recorder.recordVisit(1L);
        recorder.recordVisit(2L);
        recorder.recordVisit(3L);
        assertThat(dropped()).isEqualTo(2);

        recorder.writeQueued();
        recorder.recordVisit(2L);
        recorder.writeQueued();

        verify(jdbc, times(2)).batchUpdate(anyString(), argThat((List<Object[]> rows) -> rows.size() == 1));
    }

    @Test
    @DisplayName("쓰기에 실패해도 예외를 던지지 않고, 그 고객은 다음 요청에서 다시 기록된다")
    void writeFailureIsRetriedOnNextVisit() {
        when(jdbc.batchUpdate(anyString(), anyList())).thenThrow(new DataAccessResourceFailureException("db down"));
        when(jdbc.update(anyString(), any(Object[].class))).thenThrow(new DataAccessResourceFailureException("db down"));
        var recorder = recorder(10);

        recorder.recordVisit(1L);
        assertThatCode(recorder::writeQueued).doesNotThrowAnyException();
        recorder.recordVisit(1L);
        assertThatCode(recorder::writeQueued).doesNotThrowAnyException();
        assertThatCode(() -> recorder.recordSearch("청담", false, 0)).doesNotThrowAnyException();

        verify(jdbc, times(2)).batchUpdate(anyString(), anyList());
    }

    @Test
    @DisplayName("기억하는 고객 수가 상한에 닿으면 비워서 메모리가 커지지 않는다. 다시 넣은 기록은 ON CONFLICT가 막는다")
    void rememberedMembersAreBounded() {
        var recorder = new BusinessMetricRecorder(jdbc, clock, metrics, 10, 2, false);
        recorder.recordVisit(1L);
        recorder.recordVisit(2L);
        recorder.recordVisit(3L);
        recorder.recordVisit(1L);
        recorder.writeQueued();

        verify(jdbc).batchUpdate(anyString(), argThat((List<Object[]> rows) -> rows.size() == 4));
    }

    @Test
    @DisplayName("큐가 가득 차도 요청은 정상으로 처리된다")
    void requestSucceedsWhenQueueIsFull() throws Exception {
        var recorder = recorder(1);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new PingController())
                .addFilter(new MemberVisitFilter(recorder), "/api/user/*")
                .build();

        for (long memberId = 1; memberId <= 3; memberId++) {
            mvc.perform(get("/api/user/ping").header("X-Member-Id", memberId)).andExpect(status().isOk());
        }

        assertThat(dropped()).isEqualTo(2);
        verify(jdbc, never()).batchUpdate(anyString(), anyList());
    }

    @RestController
    static class PingController {
        @GetMapping("/api/user/ping")
        String ping() {
            return "ok";
        }
    }
}
