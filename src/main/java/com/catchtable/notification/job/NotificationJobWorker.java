package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.ArrayList;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.locks.ReentrantLock;
import java.util.concurrent.atomic.AtomicBoolean;

// NOTIFY, REFRESH·QUEUE, PUSH를 독립적으로 가져오고, 실제 연결 쓰기는 전용 풀에서 수행한다.
// PUSH는 외부 HTTP 호출이라 따로 둬서 SSE를 늦추지 않는다.
// 커밋 직후 신호(wake)로 바로 처리하고, 1초마다 안전망으로 한 번 더 확인한다.
@Slf4j
@Component
public class NotificationJobWorker {

    private static final int NOTIFY_CONCURRENCY = 2; // 동시에 SSE를 쓰는 NOTIFY 수 (SSE 쓰기 풀 writes-per-lane보다 작게)
    static final int NOTIFY_BATCH = 64;              // 가져갔지만 결과를 아직 기록하지 않은 NOTIFY 최대 수 (= 가져가기·결과 기록 TX 한 번의 최대)
    static final Duration LEASE = Duration.ofSeconds(30);
    static final int MAX_ATTEMPTS = 3;
    static final Duration DELIVERY_RETRY_DELAY = Duration.ofSeconds(2);
    static final Duration RETENTION = Duration.ofDays(7);

    private final NotificationJobProcessor processor;
    private final NotificationJobSender sender;
    private final PushJobSender pushSender;
    private final Clock clock;

    private final Lane notifyLane;
    private final Lane fanoutLane;
    private final Lane pushLane;
    private final boolean safetyNetEnabled;
    private final Semaphore notifySlots = new Semaphore(NOTIFY_BATCH);
    private final Semaphore notifySends = new Semaphore(NOTIFY_CONCURRENCY);
    private final ConcurrentLinkedQueue<NotificationJobProcessor.Completion> notifyResults = new ConcurrentLinkedQueue<>();
    private final ReentrantLock resultFlush = new ReentrantLock();
    private final ExecutorService notifyDeliveries = Executors.newThreadPerTaskExecutor(
            Thread.ofVirtual().name("notification-delivery-", 0).factory());

    public NotificationJobWorker(NotificationJobProcessor processor, NotificationJobSender sender,
                                 PushJobSender pushSender, Clock clock,
                                 @Value("${notification.job.safety-net-enabled:true}") boolean safetyNetEnabled) {
        this.processor = processor;
        this.sender = sender;
        this.pushSender = pushSender;
        this.clock = clock;
        this.safetyNetEnabled = safetyNetEnabled;
        this.notifyLane = new Lane("notification-notify", Set.of(NotificationJobKind.NOTIFY));
        this.fanoutLane = new Lane("notification-fanout", Set.of(NotificationJobKind.REFRESH, NotificationJobKind.QUEUE,
                NotificationJobKind.REFRESH_APP, NotificationJobKind.QUEUE_APP));
        // 같은 회원 PUSH끼리 순서를 맞추지 않는다 (가져오기 쿼리의 순서 조건이 PUSH에 걸리지 않음)
        this.pushLane = new Lane("notification-push", Set.of(NotificationJobKind.PUSH));
    }

    // 커밋 직후 호출 (요청 스레드). 표시만 하고 바로 돌아간다
    public void wake(NotificationJobKind kind) {
        switch (kind) {
            case NOTIFY -> notifyLane.wake();
            case REFRESH, QUEUE, REFRESH_APP, QUEUE_APP -> fanoutLane.wake();
            case PUSH -> pushLane.wake();
        }
    }

    // 안전망: 신호가 빠졌거나 재시작 전에 남은 작업, 멈춘 작업을 1초 안에 처리
    @Scheduled(fixedDelay = 1000)
    public void safetyNet() {
        if (!safetyNetEnabled) {
            return; // 테스트에서만 끔: 다른 테스트 컨텍스트가 job을 가져가지 않게
        }
        notifyLane.wake();
        fanoutLane.wake();
        pushLane.wake();
    }

    // 끝난 지 7일 지난 작업 정리
    @Scheduled(cron = "0 0 4 * * *", zone = "Asia/Seoul")
    public void cleanup() {
        int deleted = processor.deleteFinishedBefore(OffsetDateTime.now(clock).minus(RETENTION));
        if (deleted > 0) {
            log.info("알림 작업 정리: {}건 삭제", deleted);
        }
    }

    @PreDestroy
    public void shutdown() {
        notifyLane.executor.shutdownNow();
        fanoutLane.executor.shutdownNow();
        pushLane.executor.shutdownNow();
        notifyDeliveries.shutdownNow();
    }

    // 작업 1개 전송 + 결과 기록. 예외가 나면 PROCESSING으로 남고, lease가 지나면 다시 시도된다
    private void process(NotificationJob job) {
        try {
            processOrThrow(job);
        } catch (RuntimeException e) {
            failed(job, e);
        }
    }

    private void processOrThrow(NotificationJob job) {
        Runnable checkClaim = new ClaimProgress(job);
        switch (job.getKind()) {
            case NOTIFY -> processor.complete(job.getId(), job.getAttemptCount(), sender.sendNotify(job, checkClaim));
            case REFRESH, REFRESH_APP -> {
                var result = sender.sendRefresh(job, checkClaim);
                processor.completeFanout(job.getId(), job.getAttemptCount(), result.recipients(), result.sentCount());
            }
            case QUEUE, QUEUE_APP -> {
                var result = sender.sendQueue(job, checkClaim);
                processor.completeFanout(job.getId(), job.getAttemptCount(), result.recipients(), result.sentCount());
            }
            case PUSH -> processor.complete(job.getId(), job.getAttemptCount(), pushSender.send(job, checkClaim));
        }
    }

    // 보내지 못한 작업: 다른 앱에 넘기기, 짧은 재시도, 그 밖은 lease 뒤 재시도
    private void failed(NotificationJob job, RuntimeException failure) {
        if (failure instanceof NotificationJobSender.HandOff) {
            try {
                processor.handOff(job);
            } catch (RuntimeException e) {
                log.warn("알림 작업을 다른 앱에 넘기지 못함, lease 뒤 다시 시도 jobId={}", job.getId(), e);
            }
        } else if (failure instanceof NotificationJobSender.DeliveryRetry) {
            // 같은 매장·회원의 다음 작업이 30초 lease 동안 막히지 않게 현재 시도의 lease만 줄인다.
            log.warn("알림 전송 기한 초과, {} 뒤 다시 시도 jobId={}, kind={}", DELIVERY_RETRY_DELAY, job.getId(), job.getKind());
            try {
                processor.renew(job, DELIVERY_RETRY_DELAY);
            } catch (RuntimeException ignored) {
                // 줄이지 못하면 원래 lease 뒤 다시 시도된다.
            }
        } else {
            log.warn("알림 작업 처리 실패, lease 뒤 다시 시도 jobId={}, kind={}", job.getId(), job.getKind(), failure);
        }
    }

    // 실제 연결에 쓰기 직전에만 연장한다. 긴 순번 발송 도중 처리권을 잃으면 다음 수신자부터 중단한다.
    private final class ClaimProgress implements Runnable {
        private final NotificationJob job;
        private OffsetDateTime nextCheck;

        private ClaimProgress(NotificationJob job) {
            this.job = job;
            this.nextCheck = job.getLeaseUntil().minus(LEASE.dividedBy(2));
        }

        @Override
        public void run() {
            var now = OffsetDateTime.now(clock);
            if (now.isBefore(nextCheck)) return;
            if (!processor.renew(job, LEASE)) throw new IllegalStateException("알림 작업 처리권이 만료되었습니다.");
            nextCheck = now.plus(LEASE.dividedBy(2));
        }
    }

    // NOTIFY: 가져가기는 빈 자리만큼 묶음으로(TX 1번), 쓰기는 최대 NOTIFY_CONCURRENCY건씩 동시에 한다.
    // 레인은 쓰기를 기다리지 않아 한 연결이 느려도 다른 회원 작업을 계속 가져간다.
    private void dispatchNotify(NotificationJob job) {
        notifySlots.acquireUninterruptibly();
        try {
            notifyDeliveries.execute(() -> deliverNotify(job));
        } catch (RejectedExecutionException stopped) {
            notifySlots.release();
            throw stopped;
        }
    }

    private void deliverNotify(NotificationJob job) {
        NotificationJobResult result;
        notifySends.acquireUninterruptibly();
        try {
            result = sender.sendNotify(job, new ClaimProgress(job));
        } catch (RuntimeException e) {
            failed(job, e);
            notifySlots.release();
            notifyLane.wake();
            return;
        } finally {
            notifySends.release();
        }
        notifyResults.add(new NotificationJobProcessor.Completion(job.getId(), job.getAttemptCount(), result));
        flushNotifyResults();
    }

    // 쌓인 결과를 TX 1번에 기록한다. 기록 중에 끝난 결과는 기록하던 스레드가 이어서 가져간다(한 번에 한 스레드)
    private void flushNotifyResults() {
        while (!notifyResults.isEmpty() && resultFlush.tryLock()) {
            var completions = new ArrayList<NotificationJobProcessor.Completion>();
            try {
                for (NotificationJobProcessor.Completion c;
                     completions.size() < NOTIFY_BATCH && (c = notifyResults.poll()) != null; ) {
                    completions.add(c);
                }
                if (!completions.isEmpty()) processor.completeAll(completions);
            } catch (RuntimeException e) {
                log.warn("알림 결과 묶음 기록 실패, lease 뒤 다시 시도 jobs={}", completions.size(), e);
            } finally {
                resultFlush.unlock();
                notifySlots.release(completions.size());
                notifyLane.wake();
            }
        }
    }

    // 전송 스레드 하나. 동시에 하나만 돌고, 도는 중에 온 신호는 pending으로 남겨 끝난 뒤 한 번 더 확인한다
    private final class Lane {
        private final String name;
        private final Set<NotificationJobKind> kinds;
        private final ExecutorService executor;
        private final AtomicBoolean pending = new AtomicBoolean();
        private final AtomicBoolean running = new AtomicBoolean();

        private Lane(String name, Set<NotificationJobKind> kinds) {
            this.name = name;
            this.kinds = kinds;
            this.executor = Executors.newSingleThreadExecutor(Thread.ofPlatform().name(name).daemon().factory());
        }

        void wake() {
            pending.set(true);
            schedule();
        }

        // 이미 돌고 있으면 새로 넣지 않음 (실행 대기열이 쌓이지 않게)
        private void schedule() {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            try {
                executor.execute(this::drain);
            } catch (RejectedExecutionException e) {
                running.set(false); // 종료 중
            }
        }

        private void drain() {
            try {
                while (pending.getAndSet(false)) {
                    drainOnce();
                }
            } finally {
                running.set(false);
                if (pending.get()) {
                    schedule(); // running을 내리는 사이에 온 신호
                }
            }
        }

        // 가져갈 작업이 없을 때까지 묶음으로 가져와 보낸다
        private void drainOnce() {
            try {
                boolean notify = kinds.contains(NotificationJobKind.NOTIFY);
                while (!executor.isShutdown()) {
                    int limit = notify ? notifySlots.availablePermits() : 1;
                    if (limit == 0) return; // 결과를 기록하면 다시 깨운다
                    var batch = processor.claim(kinds, limit, LEASE, MAX_ATTEMPTS);
                    if (!batch.advanced()) return;
                    if (notify) batch.jobs().forEach(NotificationJobWorker.this::dispatchNotify);
                    else batch.jobs().forEach(NotificationJobWorker.this::process);
                }
            } catch (RuntimeException e) {
                log.warn("알림 작업 가져오기 실패, 다음 확인 때 다시 시도 lane={}", name, e);
            }
        }
    }
}
