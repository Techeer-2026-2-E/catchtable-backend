package com.catchtable.notification.job;

import com.catchtable.notification.dto.NotificationType;
import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class NotificationStagesUnitTest {

    // 검토 F2: 가까운 시각의 깨우기는 하나로 합친다
    @Test
    @SuppressWarnings("unchecked")
    void nearbyWakesAreCoalesced() {
        var worker = mock(NotificationJobWorker.class);
        ObjectProvider<NotificationJobWorker> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(worker);
        var stages = new NotificationStages(true, true, null, new ObjectMapper(), Clock.systemUTC(),
                new SimpleMeterRegistry(), provider);
        try {
            var at = OffsetDateTime.now(Clock.systemUTC()).plusSeconds(1);
            for (int i = 0; i < 10; i++) stages.wakePushAfterCommit(at); // TX 밖이라 바로 예약된다
            assertThat(stages.scheduledWakes()).isLessThanOrEqualTo(2); // 250ms 칸 경계에 걸리면 2개
            verify(worker, timeout(3000).atLeastOnce()).wake(NotificationJobKind.PUSH);
            verify(worker, after(500).atMost(2)).wake(NotificationJobKind.PUSH);
        } finally {
            stages.stopTimers();
        }
    }

    // 검토 F6: 끈 상태에서 재전송도 꺼져 있으면 보류 PUSH 해제 UPDATE 하나만 하고, UUID eventId를 숫자로 바꾸려 하지 않는다
    @Test
    void theSwitchedOffPathDoesOnlyThePushRelease() throws Exception {
        var jdbc = mock(JdbcTemplate.class);
        var stages = new NotificationStages(false, false, jdbc, new ObjectMapper(), Clock.systemUTC(),
                new SimpleMeterRegistry(), null);
        var now = OffsetDateTime.now();
        var job = NotificationJob.notify("k", 1L, NotificationType.RESERVATION_CANCELED, 1L, null,
                "{\"eventId\":\"3f2c9a1e-0000-0000-0000-000000000000\"}", now);
        job.claim(now, Duration.ofSeconds(30));
        job.complete(NotificationJobResult.SENT, now);

        stages.finished(job);

        verify(jdbc, times(1)).update(contains("set not_before = null"), eq("k:PUSH"));
        verifyNoMoreInteractions(jdbc);
        stages.stopTimers();
    }
}
