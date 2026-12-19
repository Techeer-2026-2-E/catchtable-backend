package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

// NOTIFY 레인: 빈 자리만큼 묶음으로 가져오고, 보낸 결과는 모아서 기록한다. 재시도할 작업은 결과에서 빠지고 lease만 줄인다
class NotificationNotifyBatchTest {
    private final NotificationJobProcessor processor = mock(NotificationJobProcessor.class);
    private final NotificationJobSender sender = mock(NotificationJobSender.class);
    private final NotificationJobWorker worker = new NotificationJobWorker(processor, sender, mock(PushJobSender.class),
            Clock.systemUTC(), false);

    @AfterEach
    void stop() {
        worker.shutdown();
    }

    @Test
    void aBatchIsClaimedTogetherAndResultsAreRecordedTogether() {
        var sent = job(1L);
        var retry = job(2L);
        var gone = job(3L);
        when(processor.claim(anyCollection(), anyInt(), any(), anyInt()))
                .thenReturn(new NotificationJobProcessor.ClaimBatch(List.of(sent, retry, gone), true))
                .thenReturn(new NotificationJobProcessor.ClaimBatch(List.of(), false));
        when(sender.sendNotify(eq(sent), any())).thenReturn(NotificationJobResult.SENT);
        when(sender.sendNotify(eq(retry), any())).thenThrow(new NotificationJobSender.DeliveryRetry());
        when(sender.sendNotify(eq(gone), any())).thenReturn(NotificationJobResult.NO_CONNECTION);

        var recorded = new ConcurrentLinkedQueue<NotificationJobProcessor.Completion>();
        doAnswer(call -> recorded.addAll(call.getArgument(0))).when(processor).completeAll(anyList());

        worker.wake(NotificationJobKind.NOTIFY);

        verify(processor, timeout(2000)).renew(retry, NotificationJobWorker.DELIVERY_RETRY_DELAY);
        await().atMost(Duration.ofSeconds(2)).until(() -> recorded.size() == 2);
        assertThat(recorded).containsExactlyInAnyOrder(
                new NotificationJobProcessor.Completion(1L, 1, NotificationJobResult.SENT),
                new NotificationJobProcessor.Completion(3L, 1, NotificationJobResult.NO_CONNECTION));
        verify(processor, atLeastOnce()).claim(anyCollection(), eq(NotificationJobWorker.NOTIFY_BATCH), any(), anyInt());
        verify(processor, never()).complete(any(), anyInt(), any());
    }

    private static NotificationJob job(Long id) {
        NotificationJob job = mock(NotificationJob.class);
        when(job.getId()).thenReturn(id);
        when(job.getKind()).thenReturn(NotificationJobKind.NOTIFY);
        when(job.getAttemptCount()).thenReturn(1);
        when(job.getLeaseUntil()).thenReturn(OffsetDateTime.now().plus(NotificationJobWorker.LEASE));
        return job;
    }
}
