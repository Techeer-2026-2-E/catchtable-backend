package com.catchtable.waiting.service;

import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.waiting.dto.WaitingLane;
import com.catchtable.waiting.dto.WaitingReceiptResponse;
import com.catchtable.waiting.dto.WaitingSubmission;
import com.catchtable.waiting.repository.ReceiptWorkRepository;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;

/** Redis schedules lanes. Only the PostgreSQL ledger can select a receipt or authorize registration. */
@Service
public class WaitingDispatch {
    private static final Logger log=LoggerFactory.getLogger(WaitingDispatch.class);
    private static final String READY="ct:waiting:{dispatch}:ready", ORDER="ct:waiting:{dispatch}:order";
    private static final String OFFER="""
            if not redis.call('ZSCORE',KEYS[1],ARGV[1]) then
              redis.call('ZADD',KEYS[1],redis.call('INCR',KEYS[2]),ARGV[1])
            end
            return 1
            """;
    private final RedisEndpoint redis;
    private final ReceiptWorkRepository ledger;
    private final ReceiptRegistration registration;
    private final MeterRegistry meters;
    private final boolean enabled,immediate;
    private final int quantum;
    private final long scanNanos;
    // Not synchronized: HTTP requests call this on virtual threads, and the scan below waits for a pool
    // connection. On JDK 21 a virtual thread parked or blocked inside a monitor pins its carrier, so the
    // threads that hold connections could not resume and the pool deadlocked.
    private final ReentrantLock reconciling=new ReentrantLock();
    private UUID reconciled;
    private long nextScan;

    public WaitingDispatch(@Qualifier("waitingRedis") RedisEndpoint redis, ReceiptWorkRepository ledger,
            ReceiptRegistration registration, MeterRegistry meters,
            @Value("${waiting.dispatch.enabled:false}") boolean enabled,
            @Value("${waiting.dispatch.immediate:true}") boolean immediate,
            @Value("${waiting.dispatch.quantum:16}") int quantum,
            @Value("${waiting.dispatch.reconcile-ms:300}") long scanMs) {
        if(quantum<1||scanMs<1) throw new IllegalArgumentException("Invalid receipt dispatch settings");
        this.redis=redis;this.ledger=ledger;this.registration=registration;this.meters=meters;
        this.enabled=enabled;this.immediate=immediate;this.quantum=quantum;scanNanos=TimeUnit.MILLISECONDS.toNanos(scanMs);
    }

    private static void offer(RedisEndpoint.Session s,WaitingLane lane) {
        s.commands().eval(OFFER, ScriptOutputType.INTEGER,new String[]{READY,ORDER},lane.key());
    }

    private void reconcile(RedisEndpoint.Session session) {
        reconciling.lock();
        try {
            long now=System.nanoTime();
            if(session.generation().equals(reconciled) && now<nextScan) return;
            // Re-publish every unfinished lane on a fresh master/connection before taking hints from it.
            for(var lane:ledger.lanes()) offer(session,lane);
            reconciled=session.generation();
            nextScan=now+scanNanos;
        } finally {
            reconciling.unlock();
        }
    }

    public WaitingReceiptResponse afterCommit(long member,WaitingSubmission.Receipt accepted) {
        var r=accepted.response();
        if (!accepted.created()) return registration.view(member,r.receiptId());
        if (!enabled || !immediate || !accepted.idleHead() || TransactionSynchronizationManager.isActualTransactionActive()) return r;
        try {
            var lane=new WaitingLane(r.storeId(),r.receivedDate());
            try {
                redis.use(s->{reconcile(s);offer(s,lane);return true;});
            } catch(RedisException hintLost) {
                // The hint only wakes other workers. The ledger alone decides the head, so keep going.
                meters.counter("waiting.dispatch.redis.unavailable").increment();
            }
            var head=registration.claim(lane,r.receiptId());
            boolean issuedHere=head.isPresent() && registration.complete(head.get());
            // With issued notices on, a number the worker issued first is announced by WAITING_REGISTERED,
            // so answer 202 rather than a 201 that the contract promises is never notified.
            if(!issuedHere && registration.notifiesQueued()) return r;
            return registration.view(member,r.receiptId());
        } catch(RuntimeException failure) {
            // The caller already owns a committed ticket; independent reconciliation will retry delivery.
            meters.counter("waiting.dispatch.immediate.deferred").increment();
            return r;
        }
    }

    // Cancellation remains available through PostgreSQL while the Redis queue is being recovered.
    @Scheduled(scheduler="waitingReceiptScheduler",fixedDelayString="${waiting.dispatch.cancel-scan-ms:250}")
    public void reconcileCancellations() {
        if(!enabled) return;
        for(var lane:ledger.cancellationLanes()) {
            for(int i=0;i<quantum && registration.settleOneCancel(lane);i++) { /* drain a bounded slice */ }
        }
    }

    @Scheduled(scheduler="waitingReceiptScheduler",fixedDelayString="${waiting.dispatch.poll-ms:25}")
    public void tick() {
        if(!enabled) return;
        WaitingLane lane;
        try {
            var hint=redis.use(s->{reconcile(s);return s.commands().zpopmin(READY);});
            if(hint==null || !hint.hasValue()) return;
            lane=WaitingLane.parse(hint.getValue());
        } catch(RedisException unavailable) {
            meters.counter("waiting.dispatch.redis.unavailable").increment();
            // Every unfinished lane is in the ledger. Keep issuing numbers until Redis returns;
            // reconcile() republishes them on the next connection.
            for(var unfinished:ledger.lanes()) advanceQuietly(unfinished);
            return;
        }
        if(!advanceQuietly(lane)) return;
        try {
            if(ledger.hasWork(lane)) redis.use(s->{reconcile(s);offer(s,lane);return true;});
        } catch(RedisException unavailable) {
            meters.counter("waiting.dispatch.redis.unavailable").increment();
        }
    }

    // One failing lane must not stop the others; its rows stay in the ledger for the next pass.
    private boolean advanceQuietly(WaitingLane lane) {
        try {
            advance(lane);
            return true;
        } catch(RuntimeException failure) {
            meters.counter("waiting.dispatch.retry").increment();
            log.warn("Waiting dispatch failed; ledger retains unfinished work",failure);
            return false;
        }
    }

    private void advance(WaitingLane lane) {
        var head = registration.claimPrefix(lane,null,quantum);
        if (head.isEmpty()) return;
        try {
            registration.complete(head.get());
        } catch (RuntimeException batchFailure) {
            // A later member (for example, the SSE capacity boundary) must not prevent
            // an earlier valid head from completing. The batch transaction has rolled back.
            if (head.get().rows().size()==1) throw batchFailure;
            registration.completeFirstAndReleaseRemainder(head.get());
            meters.counter("waiting.dispatch.batch.fallback").increment();
        }
    }
}
