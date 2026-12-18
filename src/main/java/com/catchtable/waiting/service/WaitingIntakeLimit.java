package com.catchtable.waiting.service;

import com.catchtable.global.exception.BusinessException;
import com.catchtable.global.exception.ErrorCode;
import com.catchtable.waiting.dto.WaitingLane;
import com.catchtable.waiting.repository.WaitingReceiptRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PostConstruct;
import lombok.Getter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.BooleanSupplier;

/**
 * Time-based intake limit. Each app samples every ledger lane of today and derives the lane's drain rate
 * (receipts that left PENDING/PROCESSING per second) from the shared counters, then stores
 * floor(rate * max-wait) in waiting_intake_day.time_limit. Every admission check uses
 * LEAST(capacity,time_limit), so the three admission paths share one bound and capacity stays the final cap.
 */
@Component
public class WaitingIntakeLimit {
    /** 429 with a computed Retry-After. Plain BusinessException keeps the original fixed header. */
    @Getter
    public static final class Full extends BusinessException {
        private final long retryAfterSeconds;

        Full(long retryAfterSeconds) {
            super(ErrorCode.WAITING_INTAKE_FULL);
            this.retryAfterSeconds = retryAfterSeconds;
        }
    }

    record Sample(long at, long drained) {}

    /** stalled: nothing drained for a whole window while receipts wait, so the expected wait is unbounded. */
    /** decided: this app saw enough to set the shared bound. A short history (restart) must not overwrite another app's bound. */
    record Estimate(int capacity, int pending, double rate, Integer limit, boolean stalled, boolean decided) {
        double expectedWaitSeconds() { return rate > 0 ? pending / rate : 0; }
    }

    // A rate over less than one second of samples is noise.
    private static final long MIN_SPAN_MS = 1000;

    private final WaitingReceiptRepository receipts;
    private final Clock clock;
    private final boolean enabled;
    private final long maxWaitSeconds, maxRetryAfterSeconds, windowMs;
    private final Counter timeRejected, capacityRejected;
    private final Map<WaitingLane, ArrayDeque<Sample>> history = new HashMap<>();
    private volatile Map<WaitingLane, Estimate> estimates = Map.of();
    private volatile double expectedWait;
    private volatile int stalledLanes;

    public WaitingIntakeLimit(WaitingReceiptRepository receipts, Clock clock, MeterRegistry meters,
                              @Value("${waiting.intake.time-limit.enabled:false}") boolean enabled,
                              @Value("${waiting.intake.time-limit.max-wait:60s}") Duration maxWait,
                              @Value("${waiting.intake.time-limit.max-retry-after:10s}") Duration maxRetryAfter,
                              @Value("${waiting.intake.time-limit.window:10s}") Duration window) {
        if (maxWait.toSeconds() < 1 || maxRetryAfter.toSeconds() < 1 || window.toMillis() < MIN_SPAN_MS)
            throw new IllegalArgumentException("Invalid waiting intake time limit settings");
        this.receipts = receipts;
        this.clock = clock;
        this.enabled = enabled;
        this.maxWaitSeconds = maxWait.toSeconds();
        this.maxRetryAfterSeconds = maxRetryAfter.toSeconds();
        this.windowMs = window.toMillis();
        this.timeRejected = meters.counter("waiting.intake.rejected", "limit", "time");
        this.capacityRejected = meters.counter("waiting.intake.rejected", "limit", "capacity");
        meters.gauge("waiting.intake.expected.wait.seconds", this, l -> l.expectedWait);
        meters.gauge("waiting.intake.stalled.lanes", this, l -> l.stalledLanes);
    }

    // A bound written by an earlier run with the switch on must not keep limiting after it is turned off.
    @PostConstruct
    void clearWhenDisabled() {
        if (!enabled) receipts.clearTimeLimits();
    }

    @Scheduled(scheduler = "waitingReceiptScheduler", fixedDelayString = "${waiting.intake.time-limit.refresh-ms:500}")
    public synchronized void refresh() {
        if (!enabled) return;
        long now = clock.millis();
        var next = new HashMap<WaitingLane, Estimate>();
        double worst = 0;
        int stalled = 0;
        for (var day : receipts.ledgerDays(LocalDate.now(clock))) {
            var lane = new WaitingLane(day.storeId(), day.day());
            var samples = history.computeIfAbsent(lane, unused -> new ArrayDeque<>());
            samples.addLast(new Sample(now, day.drained()));
            // Keep the newest sample at least one window old, so a full window can be told apart from a short history.
            while (samples.size() > 1 && now - second(samples).at() >= windowMs) samples.removeFirst();
            var estimate = estimate(day.capacity(), day.pending(), samples);
            if (estimate.decided() && !Objects.equals(estimate.limit(), day.timeLimit())) receipts.setTimeLimit(day.storeId(), day.day(), estimate.limit());
            next.put(lane, estimate);
            worst = Math.max(worst, estimate.expectedWaitSeconds());
            if (estimate.stalled()) stalled++;
        }
        history.keySet().retainAll(next.keySet());
        estimates = next;
        expectedWait = worst;
        stalledLanes = stalled;
    }

    private static Sample second(ArrayDeque<Sample> samples) {
        var it = samples.iterator();
        it.next();
        return it.next();
    }

    Estimate estimate(int capacity, int pending, ArrayDeque<Sample> samples) {
        long span = samples.getLast().at() - samples.getFirst().at();
        long drained = samples.getLast().drained() - samples.getFirst().drained();
        // Issuing stopped: receipts wait and none left the queue for a whole window. Admit nobody new
        // (bound = current backlog) until the worker drains again; waiting receipts are unaffected.
        if (drained <= 0 && pending > 0 && span >= windowMs) return new Estimate(capacity, pending, 0, Math.min(capacity, pending), true, true);
        // Rate unknown (just started, history shorter than a window, or an idle lane):
        // apply only the fixed capacity, exactly as before this limit existed.
        // Only a full window may clear the shared bound (idle lane); a shorter history leaves it to apps that know.
        // Every running app has a full window within window + refresh-ms, so a stale bound cannot outlive that.
        if (span < MIN_SPAN_MS || drained <= 0) return new Estimate(capacity, pending, 0, null, false, span >= windowMs);
        double rate = drained * 1000.0 / span;
        return new Estimate(capacity, pending, rate, (int) Math.min(capacity, Math.floor(rate * maxWaitSeconds)), false, true);
    }

    /** Counts a 429 by the limit that caused it and returns the exception to throw. */
    public BusinessException rejection(long storeId, LocalDate day, BooleanSupplier capacityFull) {
        if (!enabled) {
            capacityRejected.increment();
            return new BusinessException(ErrorCode.WAITING_INTAKE_FULL);
        }
        (capacityFull.getAsBoolean() ? capacityRejected : timeRejected).increment();
        var e = estimates.get(new WaitingLane(storeId, day));
        if (e != null && e.stalled()) return new Full(maxRetryAfterSeconds); // no rate to predict when room opens
        if (e == null || e.rate() <= 0) return new BusinessException(ErrorCode.WAITING_INTAKE_FULL);
        // Seconds until the lane drains below its bound and the next applicant fits.
        int bound = e.limit() == null ? e.capacity() : Math.min(e.capacity(), e.limit());
        long seconds = (long) Math.ceil((e.pending() - bound + 1) / e.rate());
        return new Full(Math.clamp(seconds, 1, maxRetryAfterSeconds));
    }
}
