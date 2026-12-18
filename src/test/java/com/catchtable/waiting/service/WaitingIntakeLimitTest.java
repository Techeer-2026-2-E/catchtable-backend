package com.catchtable.waiting.service;

import com.catchtable.global.exception.BusinessException;
import com.catchtable.waiting.repository.WaitingReceiptRepository;
import com.catchtable.waiting.repository.WaitingReceiptRepository.LedgerDay;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

// 최근 발급 속도로 시간 한도를 만들고, 속도를 모르면 고정 한도만 쓰는지 본다.
class WaitingIntakeLimitTest {
    static final LocalDate DAY = LocalDate.of(2031, 2, 1);
    static final long STORE = 7;

    static final class MutableClock extends Clock {
        Instant now = Instant.parse("2031-02-01T05:00:00Z");
        @Override public Instant instant() { return now; }
        @Override public ZoneId getZone() { return ZoneId.of("Asia/Seoul"); }
        @Override public Clock withZone(ZoneId zone) { return Clock.fixed(now, zone); }
        void advance(long ms) { now = now.plusMillis(ms); }
    }

    final WaitingReceiptRepository repo = mock(WaitingReceiptRepository.class);
    final MutableClock clock = new MutableClock();
    final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    WaitingIntakeLimit limit(boolean enabled) {
        return new WaitingIntakeLimit(repo, clock, meters, enabled, Duration.ofSeconds(60), Duration.ofSeconds(10), Duration.ofSeconds(10));
    }

    void day(int capacity, int pending, long drained, Integer stored) {
        when(repo.ledgerDays(DAY)).thenReturn(List.of(new LedgerDay(STORE, DAY, capacity, pending, drained, stored)));
    }

    double rejected(String limit) {
        return meters.counter("waiting.intake.rejected", "limit", limit).count();
    }

    @Test
    void withoutARecentRateOnlyTheFixedCapacityApplies() {
        var limits = limit(true);
        day(1000, 500, 0, null);
        limits.refresh(); // just started: one sample
        clock.advance(500);
        day(1000, 500, 0, null);
        limits.refresh(); // under one second of samples
        clock.advance(5_000);
        day(1000, 500, 0, null);
        limits.refresh(); // nothing drained yet, but the history is shorter than a window (not a stall)
        clock.advance(20_000);
        day(1000, 0, 0, null);
        limits.refresh(); // idle lane: nothing waits, nothing drains
        verify(repo, never()).setTimeLimit(anyLong(), any(), any());
        assertThat(limits.rejection(STORE, DAY, () -> true)).isNotInstanceOf(WaitingIntakeLimit.Full.class);
        assertThat(meters.get("waiting.intake.expected.wait.seconds").gauge().value()).isZero();
    }

    @Test
    void theBoundIsRateTimesMaxWaitAndRetryAfterIsTheTimeUntilRoom() {
        var limits = limit(true);
        day(1000, 500, 0, null);
        limits.refresh();
        clock.advance(2000);
        day(1000, 700, 20, null); // 10 per second -> 600 within 60 seconds
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 600);
        assertThat(meters.get("waiting.intake.expected.wait.seconds").gauge().value()).isEqualTo(70.0);

        var full = (WaitingIntakeLimit.Full) limits.rejection(STORE, DAY, () -> false);
        assertThat(full.getRetryAfterSeconds()).isEqualTo(10); // ceil(101/10)=11, capped at 10
        assertThat(rejected("time")).isOne();
        assertThat(rejected("capacity")).isZero();

        clock.advance(2000);
        day(1000, 601, 60, 600); // 15 per second -> bound 900
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 900);
        clock.advance(2000);
        day(1000, 601, 90, 900); // 90 over 6 seconds -> still 15 per second, already stored
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 900);
    }

    @Test
    void theFixedCapacityStaysTheFinalCapAndRetryAfterIsAtLeastOneSecond() {
        var limits = limit(true);
        day(100, 0, 0, null);
        limits.refresh();
        clock.advance(1000);
        day(100, 100, 50, null); // 50 per second -> 3000 > capacity
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 100);
        var full = (WaitingIntakeLimit.Full) limits.rejection(STORE, DAY, () -> true);
        assertThat(full.getRetryAfterSeconds()).isOne();
        assertThat(rejected("capacity")).isOne();
    }

    @Test
    void whenIssuingStopsForAWholeWindowNewIntakeIsBlockedUntilItDrainsAgain() {
        var limits = limit(true);
        day(1000, 500, 0, null);
        limits.refresh();
        clock.advance(2000);
        day(1000, 500, 20, null);
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 600);
        clock.advance(9_000);
        day(1000, 500, 20, 600); // 9 seconds without a drain: not a whole window yet, keep the rate bound
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 600);
        clock.advance(2_000);
        day(1000, 500, 20, 600); // 11 seconds without a drain: stalled, bound = backlog (no room)
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 500);
        assertThat(meters.get("waiting.intake.stalled.lanes").gauge().value()).isOne();
        var full = (WaitingIntakeLimit.Full) limits.rejection(STORE, DAY, () -> false);
        assertThat(full.getRetryAfterSeconds()).isEqualTo(10); // no rate to predict, so the maximum
        assertThat(rejected("time")).isOne();

        clock.advance(1_000);
        day(1000, 490, 30, 500); // the worker is back: 10 drained over the 12 seconds kept -> 0.83 per second
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 50);
        assertThat(meters.get("waiting.intake.stalled.lanes").gauge().value()).isZero();
    }

    // F8: 앱 여러 대. 재시작해 표본이 짧은 앱은 다른 앱이 쓴 한도(멈춤 = 대기 건수)를 NULL로 덮지 않는다.
    @Test
    void aRestartedAppWithAShortHistoryLeavesAnotherAppsBoundAlone() {
        var restarted = limit(true);
        day(1000, 500, 20, 500); // the other app found the lane stalled
        restarted.refresh();
        clock.advance(2_000);
        day(1000, 500, 20, 500);
        restarted.refresh();
        clock.advance(5_000);
        day(1000, 500, 20, 500);
        restarted.refresh();
        verify(repo, never()).setTimeLimit(anyLong(), any(), any());
        // with a full window of its own it reaches the same verdict, and a drain is written at once
        clock.advance(4_000);
        day(1000, 500, 20, 500);
        restarted.refresh();
        verify(repo, never()).setTimeLimit(anyLong(), any(), any());
        clock.advance(1_000);
        day(1000, 490, 30, 500); // 10 drained over the 10 seconds kept -> 1 per second
        restarted.refresh();
        verify(repo).setTimeLimit(STORE, DAY, 60);
    }

    // 모든 앱이 재시작해도 낡은 한도는 한 창(10초 + 갱신 주기) 안에 정리된다: 한가한 레인은 창이 차면 NULL로 지운다.
    @Test
    void aStaleBoundIsClearedOnceAFullWindowShowsAnIdleLane() {
        var limits = limit(true);
        day(1000, 0, 20, 500);
        limits.refresh();
        clock.advance(5_000);
        limits.refresh();
        verify(repo, never()).setTimeLimit(anyLong(), any(), any());
        clock.advance(5_000);
        limits.refresh();
        verify(repo).setTimeLimit(STORE, DAY, null);
    }

    @Test
    void switchedOffKeepsTheOriginalContractAndClearsStaleBounds() {
        var limits = limit(false);
        limits.clearWhenDisabled();
        verify(repo).clearTimeLimits();
        limits.refresh();
        verify(repo, never()).ledgerDays(any());
        var rejection = limits.rejection(STORE, DAY, () -> { throw new AssertionError("not consulted"); });
        assertThat(rejection).isExactlyInstanceOf(BusinessException.class);
        assertThat(rejected("capacity")).isOne();
    }
}
