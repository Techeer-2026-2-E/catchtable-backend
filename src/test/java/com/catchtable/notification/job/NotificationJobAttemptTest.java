package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.entity.NotificationJobStatus;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.payment.PaymentTestData;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class NotificationJobAttemptTest {
    private static final LocalDate DAY = LocalDate.of(2030, 1, 2);

    @Autowired JdbcTemplate jdbc;
    @Autowired NotificationJobProcessor processor;
    @Autowired NotificationJobRepository jobs;
    @Autowired MeterRegistry meters;
    private long owner;
    private long store;

    @BeforeEach
    void prepare() {
        var data = new PaymentTestData(jdbc);
        owner = data.member("OWNER");
        store = data.store(owner);
    }

    @AfterEach
    void cleanup() {
        new PaymentTestData(jdbc).deleteStore(store, List.of(owner));
    }

    @ParameterizedTest
    @EnumSource(NotificationJobKind.class)
    void onlyTheCurrentClaimCanRecordDelivery(NotificationJobKind kind) {
        double sentBefore = results(kind, NotificationJobResult.SENT);
        enqueue(kind);
        NotificationJob first = claim(kind);
        expire(first);
        NotificationJob second = claim(kind);
        assertThat(second.getId()).isEqualTo(first.getId());
        assertThat(second.getAttemptCount()).isEqualTo(first.getAttemptCount() + 1);
        assertThat(processor.renew(first, NotificationJobWorker.LEASE)).isFalse();
        assertThat(processor.renew(second, NotificationJobWorker.LEASE)).isTrue();

        finish(first, false);
        assertThat(jobs.findById(first.getId()).orElseThrow().getStatus()).isEqualTo(NotificationJobStatus.PROCESSING);
        finish(second, true);
        finish(first, false);
        NotificationJob recorded = jobs.findById(first.getId()).orElseThrow();
        assertThat(recorded.getResult()).isEqualTo(NotificationJobResult.SENT);
        assertThat(recorded.getStatus()).isEqualTo(NotificationJobStatus.DONE);
        // 처리권을 잃은 시도의 기록은 세지 않는다
        assertThat(results(kind, NotificationJobResult.SENT)).isEqualTo(sentBefore + 1);
        if (isFanout(kind)) {
            assertThat(recorded.getRecipients()).isEqualTo(1);
            assertThat(recorded.getSentCount()).isEqualTo(1);
        }
    }

    @Test
    void failedAttemptsAreNotReportedAsSent() {
        double failedBefore = results(NotificationJobKind.NOTIFY, NotificationJobResult.ATTEMPTS_EXCEEDED);
        enqueue(NotificationJobKind.NOTIFY);
        var job = claim(NotificationJobKind.NOTIFY);
        for (int n = 1; n < NotificationJobWorker.MAX_ATTEMPTS; n++) {
            expire(job);
            job = claim(NotificationJobKind.NOTIFY);
        }
        expire(job);
        var exhausted = processor.claim(Set.of(NotificationJobKind.NOTIFY), 1,
                NotificationJobWorker.LEASE, NotificationJobWorker.MAX_ATTEMPTS);
        assertThat(exhausted.advanced()).isTrue();
        assertThat(exhausted.jobs()).isEmpty();
        assertThat(jobs.findById(job.getId()).orElseThrow().getResult())
                .isEqualTo(NotificationJobResult.ATTEMPTS_EXCEEDED);
        assertThat(results(NotificationJobKind.NOTIFY, NotificationJobResult.ATTEMPTS_EXCEEDED))
                .isEqualTo(failedBefore + 1);
    }

    // 검토 F11: cluster를 끈 가져가기도 같은 매장·날짜·앱의 앞선 앱 몫 작업이 끝나기 전에는 다음 것을 가져가지 않는다
    @ParameterizedTest
    @EnumSource(value = NotificationJobKind.class, names = {"QUEUE_APP", "REFRESH_APP"})
    void appShareJobsKeepTheirOrderWithTheSwitchOff(NotificationJobKind kind) {
        enqueue(kind);
        NotificationJob first = claim(kind);
        enqueue(kind); // 앞선 작업이 처리 중이라 새 PENDING이 생긴다
        var next = processor.claim(Set.of(kind), 10, NotificationJobWorker.LEASE, NotificationJobWorker.MAX_ATTEMPTS);
        assertThat(next.jobs()).noneMatch(j -> Long.valueOf(store).equals(j.getStoreId()));
        finish(first, true);
        assertThat(claim(kind).getId()).isNotEqualTo(first.getId());
    }

    // 검토 F5: 다른 앱이 넘긴 작업(PENDING인데 시도 이력이 있음)이 시도 횟수를 다 쓰면 FAILED 대신 NO_CONNECTION
    @Test
    void aHandedOffJobThatRunsOutOfAttemptsEndsAsNoConnection() {
        enqueue(NotificationJobKind.NOTIFY);
        jdbc.update("UPDATE notification_job SET attempt_count = ? WHERE kind = 'NOTIFY' AND member_id = ?",
                NotificationJobWorker.MAX_ATTEMPTS, owner);
        var batch = processor.claim(Set.of(NotificationJobKind.NOTIFY), 10, NotificationJobWorker.LEASE,
                NotificationJobWorker.MAX_ATTEMPTS);
        assertThat(batch.jobs()).noneMatch(j -> Long.valueOf(owner).equals(j.getMemberId()));
        var row = jdbc.queryForMap("SELECT status, result FROM notification_job WHERE kind = 'NOTIFY' AND member_id = ?", owner);
        assertThat(row).containsEntry("status", "DONE").containsEntry("result", "NO_CONNECTION");
    }

    @ParameterizedTest
    @EnumSource(value = NotificationJobKind.class, names = {"QUEUE", "REFRESH"})
    void aNewPendingJobSupersedesAnExpiredFanout(NotificationJobKind kind) {
        enqueue(kind);
        NotificationJob old = claim(kind);
        enqueue(kind);
        expire(old);
        var merged = processor.claim(Set.of(kind), 2, NotificationJobWorker.LEASE, NotificationJobWorker.MAX_ATTEMPTS);
        assertThat(merged.advanced()).isTrue();
        assertThat(merged.jobs()).isEmpty();
        assertThat(claim(kind).getId()).isNotEqualTo(old.getId());
        finish(old, true);
        assertThat(jobs.findById(old.getId()).orElseThrow().getResult()).isEqualTo(NotificationJobResult.MERGED);
    }

    private double results(NotificationJobKind kind, NotificationJobResult result) {
        var counter = meters.find("notification.job.results")
                .tags("lane", NotificationJobMetrics.lane(kind), "result", result.name()).counter();
        return counter == null ? 0 : counter.count();
    }

    private void enqueue(NotificationJobKind kind) {
        var now = OffsetDateTime.now();
        switch (kind) {
            case NOTIFY -> jobs.insertNotifyIfAbsent("attempt-" + owner, owner, "RESERVATION_CANCELED", 1L, null, "{}", now);
            case REFRESH -> jobs.coalesceRefresh(store, now);
            case QUEUE -> jobs.coalesceQueue(store, DAY, now);
            case REFRESH_APP -> jobs.insertRefreshForInstance(store, "attempt-app", now);
            case QUEUE_APP -> jobs.insertQueueForInstance(store, DAY, "attempt-app", now);
            case PUSH -> jobs.insertPushIfAbsent("attempt-" + owner + ":PUSH", owner, "RESERVATION_CANCELED", 1L, null, "{}", now);
        }
    }

    private static boolean isFanout(NotificationJobKind kind) {
        return kind == NotificationJobKind.REFRESH || kind == NotificationJobKind.QUEUE
                || kind == NotificationJobKind.REFRESH_APP || kind == NotificationJobKind.QUEUE_APP;
    }

    private NotificationJob claim(NotificationJobKind kind) {
        return processor.claim(Set.of(kind), 1, NotificationJobWorker.LEASE, NotificationJobWorker.MAX_ATTEMPTS).jobs().getFirst();
    }

    private void expire(NotificationJob job) {
        assertThat(jdbc.update("UPDATE notification_job SET lease_until = started_at WHERE id = ? AND status = 'PROCESSING'",
                job.getId())).isEqualTo(1);
    }

    private void finish(NotificationJob job, boolean delivered) {
        switch (job.getKind()) {
            case NOTIFY -> processor.complete(job.getId(), job.getAttemptCount(),
                    delivered ? NotificationJobResult.SENT : NotificationJobResult.NO_CONNECTION);
            case PUSH -> processor.complete(job.getId(), job.getAttemptCount(),
                    delivered ? NotificationJobResult.SENT : NotificationJobResult.NO_SUBSCRIPTION);
            case REFRESH, QUEUE, REFRESH_APP, QUEUE_APP -> processor.completeFanout(job.getId(), job.getAttemptCount(), 1, delivered ? 1 : 0);
        }
    }
}
