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
    final com.catchtable.notification.repository.NotificationRepository inbox =
            mock(com.catchtable.notification.repository.NotificationRepository.class);
    final ObjectMapper mapper = new ObjectMapper().registerModule(new JavaTimeModule());
    final NotificationStages stages = mock(NotificationStages.class);
    final NotificationJobRecorder recorder = new NotificationJobRecorder(mock(NotificationJobRepository.class), batches,
            mock(NotificationJobWorker.class), mapper, push, mock(NotificationCluster.class), Clock.systemUTC(), inbox,
            stages);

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

    // N3: 단계적 전달을 켜면 묶음 PUSH도 보류(앞 단계 SSE 결과가 기록될 때 실행 시각이 정해짐)로 저장한다
    @Test
    void withStagedDeliveryBatchPushesAreHeld() {
        when(stages.enabled()).thenReturn(true);
        when(push.isEnabled()).thenReturn(true);
        when(batches.insertInbox(anyList(), any())).thenReturn(Map.of());
        recorder.record(new CustomerNotificationBatch(List.of(
                WaitingRegisteredPayload.event(5, UUID.randomUUID(), 10, 1, 1, "매장", LocalDate.of(2031, 2, 1)))));
        verify(batches).insertJobs(eq("PUSH"), anyList(), any(), eq(NotificationStages.HELD));
        verify(batches, org.mockito.Mockito.never()).insertJobs(eq("PUSH"), anyList(), any());
    }

    @Test
    void callsAndNonCustomerEventsAreRejectedFromBatches() {
        var call = com.catchtable.waiting.dto.WaitingCallNotification.of(1L, 2L, 3, "매장",
                java.time.OffsetDateTime.now(), java.time.OffsetDateTime.now());
        assertThatThrownBy(() -> new CustomerNotificationBatch(List.of(call))).isInstanceOf(IllegalArgumentException.class);
    }

    // N2: 묶음으로 새로 저장한 알림함 id(RETURNING)와, 이미 있던 행이면 조회한 id를 NOTIFY·PUSH 본문 eventId로 쓴다
    @Test
    @SuppressWarnings("unchecked")
    void withReplayTheEventIdIsTheInboxIdForNewAndExistingRows() throws Exception {
        org.springframework.test.util.ReflectionTestUtils.setField(recorder, "replayEnabled", true);
        when(push.isEnabled()).thenReturn(true);
        var fresh = WaitingRegisteredPayload.event(5, UUID.randomUUID(), 10, 1, 1, "매장", LocalDate.of(2031, 2, 1));
        var existing = WaitingRegisteredPayload.event(6, UUID.randomUUID(), 11, 2, 1, "매장", LocalDate.of(2031, 2, 1));
        when(batches.insertInbox(anyList(), any())).thenReturn(Map.of(NotificationJobRecorder.inboxKeyOf(fresh), 41L));
        when(inbox.findIdByMemberIdAndEventKey(6L, NotificationJobRecorder.inboxKeyOf(existing))).thenReturn(java.util.Optional.of(7L));
        recorder.record(new CustomerNotificationBatch(List.of(fresh, existing)));
        ArgumentCaptor<List<NotificationBatchRepository.Job>> notify = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<NotificationBatchRepository.Job>> pushed = ArgumentCaptor.forClass(List.class);
        verify(batches).insertJobs(eq("NOTIFY"), notify.capture(), any());
        verify(batches).insertJobs(eq("PUSH"), pushed.capture(), any());
        assertThat(eventIds(notify.getValue())).containsExactly("41", "7");
        assertThat(eventIds(pushed.getValue())).containsExactly("41", "7");
    }

    @Test
    @SuppressWarnings("unchecked")
    void withoutReplayTheEventIdStaysAUuid() throws Exception {
        when(batches.insertInbox(anyList(), any())).thenReturn(Map.of("ignored", 41L));
        recorder.record(new CustomerNotificationBatch(List.of(
                WaitingRegisteredPayload.event(5, UUID.randomUUID(), 10, 1, 1, "매장", LocalDate.of(2031, 2, 1)))));
        ArgumentCaptor<List<NotificationBatchRepository.Job>> notify = ArgumentCaptor.forClass(List.class);
        verify(batches).insertJobs(eq("NOTIFY"), notify.capture(), any());
        assertThat(UUID.fromString(eventIds(notify.getValue()).getFirst())).isNotNull();
    }

    private List<String> eventIds(List<NotificationBatchRepository.Job> jobs) throws Exception {
        var ids = new java.util.ArrayList<String>();
        for (var job : jobs) ids.add(mapper.readTree(job.payload()).get("eventId").asText());
        return ids;
    }
}
