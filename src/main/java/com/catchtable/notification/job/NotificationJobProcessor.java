package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.entity.NotificationJobStatus;
import com.catchtable.notification.repository.NotificationJobRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

// 작업 상태를 바꾸는 짧은 TX 모음. 네트워크 전송은 여기서 하지 않는다 (DB 연결을 오래 잡지 않게)
@Component
@RequiredArgsConstructor
public class NotificationJobProcessor {

    public record ClaimBatch(List<NotificationJob> jobs, boolean advanced) {}

    private final NotificationJobRepository repository;
    private final Clock clock;
    private final NotificationJobMetrics metrics;
    private final NotificationCluster cluster;
    private final NotificationStages stages;

    // 가져갈 작업을 잠그고 PROCESSING으로 바꾼 뒤 커밋. 반환된 작업만 보내면 된다
    @Transactional
    public ClaimBatch claim(Collection<NotificationJobKind> kinds, int limit, Duration lease, int maxAttempts) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        List<String> kindNames = kinds.stream().map(Enum::name).toList();
        List<NotificationJob> claimed = new ArrayList<>();

        // lease가 지난 작업(멈춘 시도)을 먼저, 남은 자리에 새 작업. 둘 다 부분 인덱스로 id 순서를 바로 읽는다
        List<NotificationJob> candidates = new ArrayList<>(cluster.enabled()
                ? repository.lockExpiredRouted(kindNames, now, limit, cluster.instanceId())
                : repository.lockExpired(kindNames, now, limit));
        if (candidates.size() < limit) {
            int rest = limit - candidates.size();
            candidates.addAll(cluster.enabled()
                    ? repository.lockPendingRouted(kindNames, now, rest, cluster.instanceId())
                    : repository.lockPending(kindNames, now, rest));
        }
        for (NotificationJob job : candidates) {
            // 멈췄던 REFRESH·QUEUE인데 같은 매장에 새 PENDING이 있으면, 그쪽이 최신 상태를 보낸다
            if (job.getStatus() == NotificationJobStatus.PROCESSING && hasNewerPending(job)) {
                job.merge(now);
                recordAfterCommit(job);
                continue;
            }
            // PENDING인데 시도한 적이 있으면 다른 앱이 넘긴 작업이다(보통 재시도는 PROCESSING의 lease 만료로 온다)
            boolean handedOff = job.getStatus() == NotificationJobStatus.PENDING && job.getAttemptCount() > 0;
            job.claim(now, lease);
            if (job.hasExceededAttempts(maxAttempts)) {
                // 넘긴 작업은 보낼 연결을 찾지 못한 것이라 실패 대신 NO_CONNECTION으로 끝낸다 (검토 F5)
                if (handedOff) job.complete(NotificationJobResult.NO_CONNECTION, now);
                else job.fail(now);
                stages.finished(job);
                recordAfterCommit(job);
                continue;
            }
            claimed.add(job);
        }
        markConnectedElsewhere(claimed);
        return new ClaimBatch(claimed, !candidates.isEmpty());
    }

    // N1: 연결이 다른 앱에 있는 NOTIFY 수신자를 묶음당 쿼리 한 번으로 표시한다. 전송에서 연결이 없으면
    // 표시된 작업만 넘기고 나머지는 DB 조회 없이 NO_CONNECTION으로 끝낸다
    private void markConnectedElsewhere(List<NotificationJob> claimed) {
        if (!cluster.enabled()) return;
        List<NotificationJob> notify = claimed.stream().filter(j -> j.getKind() == NotificationJobKind.NOTIFY).toList();
        if (notify.isEmpty()) return;
        var elsewhere = cluster.connectedElsewhere(notify.stream().map(NotificationJob::getMemberId).distinct().toList());
        notify.stream().filter(j -> elsewhere.contains(j.getMemberId())).forEach(NotificationJob::markConnectedElsewhere);
    }

    @Transactional
    public boolean renew(NotificationJob job, Duration lease) {
        var now = OffsetDateTime.now(clock);
        return repository.renewCurrentAttempt(job.getId(), job.getAttemptCount(), now, now.plus(lease)) == 1;
    }

    // 다른 앱에 연결된 수신자의 NOTIFY를 되돌린다 (N1, 검토 M1). 시도 횟수는 그대로 두어 앱 사이를 오가도
    // 최대 횟수에서 끝난다. 이 앱의 연결 행을 지우고, 커밋되면 다른 앱을 깨운다
    @Transactional
    public void handOff(NotificationJob job) {
        if (repository.releaseClaim(job.getId(), job.getAttemptCount()) == 1) {
            cluster.forget(job.getMemberId());
            cluster.signal(NotificationJobKind.NOTIFY);
            // 그 사이 같은 회원이 이 앱에 다시 연결했으면 행을 되살린다 (검토 F4, disconnected와 같은 방식)
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    cluster.registerIfConnected(job.getMemberId());
                }
            });
        }
    }

    public record Completion(Long jobId, int attempt, NotificationJobResult result) {}

    // NOTIFY 결과 기록
    @Transactional
    public void complete(Long jobId, int attempt, NotificationJobResult result) {
        record(jobId, attempt, result);
    }

    // NOTIFY 묶음 결과를 한 TX에 기록한다. 결과마다 연결을 빌리면 연결 풀이 붐빌 때 레인 처리량이
    // "동시 처리 수 ÷ 연결 대기 시간"으로 떨어진다 (측정: 초당 약 2건). id 순서로 잠가 순서를 일정하게 한다
    @Transactional
    public void completeAll(List<Completion> completions) {
        completions.stream().sorted(java.util.Comparator.comparing(Completion::jobId))
                .forEach(c -> record(c.jobId(), c.attempt(), c.result()));
    }

    private void record(Long jobId, int attempt, NotificationJobResult result) {
        repository.findByIdAndAttemptCountAndStatus(jobId, attempt, NotificationJobStatus.PROCESSING)
                .ifPresent(job -> {
                    job.complete(result, OffsetDateTime.now(clock));
                    stages.finished(job); // 같은 TX에서 다음 단계(웹 푸시·알림톡) 실행 시각을 정한다 (N3)
                    recordAfterCommit(job);
                });
    }

    // REFRESH·QUEUE 결과 기록
    @Transactional
    public void completeFanout(Long jobId, int attempt, int recipients, int sentCount) {
        repository.findByIdAndAttemptCountAndStatus(jobId, attempt, NotificationJobStatus.PROCESSING)
                .ifPresent(job -> {
                    job.completeFanout(recipients, sentCount, OffsetDateTime.now(clock));
                    recordAfterCommit(job);
                });
    }

    // 끝난 지 오래된 작업 삭제
    @Transactional
    public int deleteFinishedBefore(OffsetDateTime threshold) {
        return repository.deleteFinishedBefore(threshold);
    }

    // 롤백된 결과는 세지 않는다
    private void recordAfterCommit(NotificationJob job) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                metrics.finished(job);
            }
        });
    }

    private boolean hasNewerPending(NotificationJob job) {
        return switch (job.getKind()) {
            case REFRESH, REFRESH_APP -> repository.existsByKindAndStoreIdAndInstanceIdAndStatus(
                    job.getKind(), job.getStoreId(), job.getInstanceId(), NotificationJobStatus.PENDING);
            case QUEUE, QUEUE_APP -> repository.existsByKindAndStoreIdAndWaitingDateAndInstanceIdAndStatus(
                    job.getKind(), job.getStoreId(), job.getWaitingDate(), job.getInstanceId(),
                    NotificationJobStatus.PENDING);
            case NOTIFY, PUSH -> false;
        };
    }
}
