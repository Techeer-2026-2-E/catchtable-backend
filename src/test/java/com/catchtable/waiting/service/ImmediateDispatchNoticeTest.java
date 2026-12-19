package com.catchtable.waiting.service;

import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.waiting.dto.WaitingReceiptResponse;
import com.catchtable.waiting.dto.WaitingSubmission;
import com.catchtable.waiting.repository.ReceiptWorkRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// L3: 워커가 먼저 발급한 대기표는 WAITING_REGISTERED로 알린다. 알림을 켠 서버의 즉시 경로는 그때 201 대신 202를 준다.
class ImmediateDispatchNoticeTest {
    final ReceiptRegistration registration = mock(ReceiptRegistration.class);
    final WaitingDispatch dispatch = new WaitingDispatch(mock(RedisEndpoint.class), mock(ReceiptWorkRepository.class),
            registration, new SimpleMeterRegistry(), true, true, 16, 300);
    final WaitingReceiptResponse pending = new WaitingReceiptResponse(UUID.randomUUID(), 1L, LocalDate.of(2031, 2, 1), 1, 2, "PENDING");
    final WaitingSubmission.Receipt accepted = new WaitingSubmission.Receipt(pending, true, true);

    @Test
    void aNumberTheWorkerIssuedFirstIsNotAnswered201WhenNoticesAreOn() {
        when(registration.claim(any(), any())).thenReturn(Optional.empty());
        when(registration.notifiesQueued()).thenReturn(true);
        assertThat(dispatch.afterCommit(5, accepted)).isSameAs(pending);
        verify(registration, never()).view(anyLong(), any());
    }

    @Test
    void withNoticesOffTheRaceStillAnswersTheCurrentView() {
        when(registration.claim(any(), any())).thenReturn(Optional.empty());
        var registered = pending.withAhead(0);
        when(registration.view(5, pending.receiptId())).thenReturn(registered);
        assertThat(dispatch.afterCommit(5, accepted)).isSameAs(registered);
    }

    @Test
    void aNumberIssuedHereIsAnswered201() {
        var claim = new ReceiptRegistration.Claim(null, java.util.List.of(), UUID.randomUUID(), false);
        when(registration.claim(any(), any())).thenReturn(Optional.of(claim));
        when(registration.complete(claim)).thenReturn(true);
        when(registration.notifiesQueued()).thenReturn(true);
        var registered = pending.withAhead(0);
        when(registration.view(5, pending.receiptId())).thenReturn(registered);
        assertThat(dispatch.afterCommit(5, accepted)).isSameAs(registered);
    }
}
