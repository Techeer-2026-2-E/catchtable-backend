package com.catchtable.notification.job;

import com.catchtable.notification.config.WebPushProperties;
import com.catchtable.notification.dto.CustomerNotificationBatch;
import com.catchtable.notification.repository.NotificationBatchRepository;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.waiting.dto.WaitingRegisteredPayload;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 묶음 고객 알림: NOTIFY·PUSH가 같은 키 규칙(PUSH = NOTIFY 키 + ":PUSH")과 같은 본문으로 한 문장씩 저장된다.
class NotificationBatchPushTest {
    final NotificationBatchRepository batches = mock(NotificationBatchRepository.class);
    final WebPushProperties push = mock(WebPushProperties.class);
    final NotificationJobRecorder recorder = new NotificationJobRecorder(mock(NotificationJobRepository.class), batches,
            mock(NotificationJobWorker.class), new ObjectMapper().registerModule(new JavaTimeModule()), push,
            mock(NotificationCluster.class), Clock.systemUTC());

    @BeforeEach void sync() { TransactionSynchronizationManager.initSynchronization(); }
    @AfterEach void clear() { TransactionSynchronizationManager.clearSynchronization(); }

    @Test
    @SuppressWarnings("unchecked")
    void pushJobsMirrorNotifyJobsWhenWebPushIsOn() {
        when(push.isEnabled()).thenReturn(true);
        when(batches.insertInbox(anyList(), any())).thenReturn(Map.of());
        when(batches.insertJobs(any(), anyList(), any())).thenReturn(2);
        var receipt = UUID.randomUUID();
        recorder.record(new CustomerNotificationBatch(List.of(
                WaitingRegisteredPayload.event(5, receipt, 10, 1, 1, "매장", LocalDate.of(2031, 2, 1)),
                WaitingRegisteredPayload.event(6, UUID.randomUUID(), 11, 2, 1, "매장", LocalDate.of(2031, 2, 1)))));
        ArgumentCaptor<List<NotificationBatchRepository.Job>> notify = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<NotificationBatchRepository.Job>> pushed = ArgumentCaptor.forClass(List.class);
        verify(batches).insertJobs(eq("NOTIFY"), notify.capture(), any());
        verify(batches).insertJobs(eq("PUSH"), pushed.capture(), any());
        assertThat(notify.getValue().getFirst().jobKey()).isEqualTo("waiting-receipt:" + receipt + ":WAITING_REGISTERED:5");
        assertThat(pushed.getValue()).hasSize(2);
        assertThat(pushed.getValue().getFirst().jobKey()).isEqualTo(notify.getValue().getFirst().jobKey() + ":PUSH");
        assertThat(pushed.getValue().getFirst().payload()).isEqualTo(notify.getValue().getFirst().payload());
    }

    @Test
    void callsAndNonCustomerEventsAreRejectedFromBatches() {
        var call = com.catchtable.waiting.dto.WaitingCallNotification.of(1L, 2L, 3, "매장",
                java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now());
        assertThatThrownBy(() -> new CustomerNotificationBatch(List.of(call))).isInstanceOf(IllegalArgumentException.class);
    }
}
