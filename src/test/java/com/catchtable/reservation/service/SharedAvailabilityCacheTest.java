package com.catchtable.reservation.service;

import com.catchtable.global.config.AvailabilityReadPool;
import com.catchtable.global.exception.BusinessException;
import com.catchtable.global.exception.ErrorCode;
import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.reservation.dto.AvailabilityResponse;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zaxxer.hikari.HikariDataSource;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.lettuce.core.api.sync.RedisCommands;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.*;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Function;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@SuppressWarnings({"unchecked","rawtypes"})
class SharedAvailabilityCacheTest {
    private static final ZoneId SEOUL=ZoneId.of("Asia/Seoul");
    private final RedisEndpoint redis=mock(RedisEndpoint.class);
    private final ReservationAvailabilityService source=mock(ReservationAvailabilityService.class);
    private final RedisCommands<String,String> commands=mock(RedisCommands.class);
    private final SimpleMeterRegistry meters=new SimpleMeterRegistry();
    private final MutableClock clock=new MutableClock(Instant.parse("2031-01-01T00:00:00Z"));
    private final JdbcTemplate db=mock(JdbcTemplate.class);
    private final AvailabilityCache cache=cache(1,Duration.ofMillis(50));
    private final LocalDate day=LocalDate.of(2031,1,2);

    private AvailabilityCache cache(int permits,Duration wait) {
        return cache(permits,wait,false);
    }

    private AvailabilityCache cache(int permits,Duration wait,boolean localFirst) {
        return new AvailabilityCache(redis,source,JsonMapper.builder().addModule(new JavaTimeModule()).build(),
                db,meters,clock,true,"test:",permits,wait,null,localFirst);
    }

    private static final String JSON="""
            {"storeId":1,"date":"2031-01-02","partySize":2,"slots":[{"reservationStartAt":"2031-01-02T12:00:00+09:00","availableTableCount":3,"available":true}]}
            """;

    private void redisUp(List<?> lookup) {
        when(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class)).thenReturn(true);
        var session=new RedisEndpoint.Session(UUID.randomUUID(),commands);
        doAnswer(call->((Function)call.getArgument(0)).apply(session)).when(redis).use(any());
        when(commands.eval(anyString(),eq(ScriptOutputType.MULTI),any(String[].class),any(String[].class))).thenReturn((List)lookup);
    }

    @Test void localFirstServesARedisHitLocallyNoLongerThanItsRedisTtl() {
        var first=cache(1,Duration.ofMillis(50),true);
        redisUp(List.of("pinned",JSON,1500L));
        first.startTracking();
        first.get(1,day,2);
        clock.advance(Duration.ofMillis(1499));
        assertThat(first.get(1,day,2).slots()).hasSize(1);
        verify(redis,times(1)).use(any());
        assertThat(meters.get("availability.cache.local.hit").counter().count()).isEqualTo(1);
        assertThat(meters.get("availability.cache.local.miss").counter().count()).isEqualTo(1);
        clock.advance(Duration.ofMillis(1));
        first.get(1,day,2);
        verify(redis,times(2)).use(any());
        verifyNoInteractions(source);
    }

    @Test void localFirstKeepsValuesItComputedOnARedisMiss() {
        var first=cache(1,Duration.ofMillis(50),true);
        redisUp(List.of("pinned","",-2L));
        first.startTracking();
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(twoSeconds(response(1L,day)));
        first.get(1,day,2);
        first.get(1,day,2);
        verify(source,times(1)).cacheableDay(eq(1L),eq(day),eq(2),any());
        assertThat(first.cachedLocally(1,day,2)).isTrue();
        clock.advance(Duration.ofSeconds(2));
        assertThat(first.cachedLocally(1,day,2)).isFalse();
    }

    // Off: the lookup now also returns the TTL, but a Redis hit is still never kept locally.
    @Test void withoutLocalFirstEveryReadStillGoesToRedis() {
        redisUp(List.of("pinned",JSON,1500L));
        cache.startTracking();
        cache.get(1,day,2);
        cache.get(1,day,2);
        verify(redis,times(2)).use(any());
        assertThat(cache.cachedLocally(1,day,2)).isFalse();
        assertThat(meters.find("availability.cache.local.miss").counter()).isNull();
    }

    @Test void jsonHitPreservesTheSeoulOffset() {
        when(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class)).thenReturn(true);
        cache.startTracking();
        var session=new RedisEndpoint.Session(UUID.randomUUID(),commands);
        doAnswer(call->((Function)call.getArgument(0)).apply(session)).when(redis).use(any());
        when(commands.eval(anyString(),eq(ScriptOutputType.MULTI),any(String[].class),any(String[].class))).thenReturn(List.of("pinned","""
                {"storeId":1,"date":"2031-01-02","partySize":2,"slots":[{"reservationStartAt":"2031-01-02T12:00:00+09:00","availableTableCount":3,"available":true}]}
                """));
        assertThat(cache.get(1,day,2).slots().getFirst().reservationStartAt().getOffset()).isEqualTo(ZoneOffset.ofHours(9));
        verifyNoInteractions(source);
    }

    @Test void invalidPartySizeFailsExactlyLikeTheUncachedPath() {
        var uncached=new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST,"partySize");
        when(source.getAvailability(1L,day,0)).thenThrow(uncached);
        assertThatThrownBy(()->cache.get(1,day,0)).isSameAs(uncached);
        verifyNoInteractions(redis);
    }

    @Test void followersJoinTheLeaderAndAnotherKeyIsRejectedOnlyAfterTheWait() throws Exception {
        redisDown();
        var entered=new CountDownLatch(1);var finish=new CountDownLatch(1);
        var value=response(1L,day);
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenAnswer(c->{entered.countDown();finish.await(5,TimeUnit.SECONDS);return twoSeconds(value);});
        try(var callers=Executors.newFixedThreadPool(2)) {
            var a=callers.submit(()->cache.get(1,day,2));assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            var b=callers.submit(()->cache.get(1,day,2));
            try {
                long limit=System.nanoTime()+TimeUnit.SECONDS.toNanos(3);
                while(meters.find("availability.cache.join").counter()==null && System.nanoTime()<limit) Thread.sleep(1);
                assertThat(meters.get("availability.cache.join").counter().count()).isEqualTo(1);
                long start=System.nanoTime();
                assertThatThrownBy(()->cache.get(2,day,2)).isInstanceOfSatisfying(BusinessException.class,
                        e->assertThat(e.getErrorCode()).isEqualTo(ErrorCode.AVAILABILITY_BUSY));
                assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start)).isGreaterThanOrEqualTo(45);
                verify(source,never()).cacheableDay(eq(2L),any(),anyInt(),any());
            } finally { finish.countDown(); }
            assertThat(a.get()).isEqualTo(value);assertThat(b.get()).isEqualTo(value);
        }
    }

    @Test void aWaitingCallerGetsThePermitWhenTheLeaderFinishesInTime() throws Exception {
        var patient=cache(1,Duration.ofSeconds(3));
        redisDown();
        var entered=new CountDownLatch(1);var finish=new CountDownLatch(1);
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenAnswer(c->{entered.countDown();finish.await(5,TimeUnit.SECONDS);return twoSeconds(response(1L,day));});
        when(source.cacheableDay(eq(2L),eq(day),eq(2),any())).thenReturn(twoSeconds(response(2L,day)));
        try(var callers=Executors.newFixedThreadPool(2)) {
            var a=callers.submit(()->patient.get(1,day,2));assertThat(entered.await(3,TimeUnit.SECONDS)).isTrue();
            var b=callers.submit(()->patient.get(2,day,2));
            Thread.sleep(100);
            assertThat(b.isDone()).isFalse();
            finish.countDown();
            assertThat(b.get(3,TimeUnit.SECONDS).storeId()).isEqualTo(2L);
            assertThat(a.get(3,TimeUnit.SECONDS).storeId()).isEqualTo(1L);
        }
        assertThat(meters.find("availability.cache.busy").counter()).isNull();
    }

    @Test void redisOutageServesTheLocalCopyUntilItsExpiry() {
        redisDown();
        var value=response(1L,day);
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(twoSeconds(value));
        assertThat(cache.get(1,day,2)).isEqualTo(value);
        clock.advance(Duration.ofMillis(1999));
        assertThat(cache.get(1,day,2)).isEqualTo(value);
        assertThat(meters.get("availability.cache.local.hit").counter().count()).isEqualTo(1);
        verify(source,times(1)).cacheableDay(eq(1L),eq(day),eq(2),any());
        clock.advance(Duration.ofMillis(1));
        cache.get(1,day,2);
        verify(source,times(2)).cacheableDay(eq(1L),eq(day),eq(2),any());
        verify(source,never()).getAvailability(anyLong(),any(),anyInt());
    }

    @Test void localCopyStopsAtSeoulMidnightAndBookingDeadline() {
        redisDown();
        // 23:59:59.500 in Seoul: the day's value may not outlive midnight even though 2s have not passed.
        clock.set(LocalDateTime.of(2031,1,1,23,59,59,500_000_000).atZone(SEOUL).toInstant());
        Instant midnight=LocalDate.of(2031,1,2).atStartOfDay(SEOUL).toInstant();
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(new ReservationAvailabilityService.CacheableDay(response(1L,day),midnight));
        cache.get(1,day,2);
        clock.set(midnight.minusMillis(1));
        cache.get(1,day,2);
        verify(source,times(1)).cacheableDay(eq(1L),eq(day),eq(2),any());
        clock.set(midnight);
        cache.get(1,day,2);
        verify(source,times(2)).cacheableDay(eq(1L),eq(day),eq(2),any());

        // A slot's booking deadline 300ms away ends the copy then.
        Instant deadline=clock.instant().plusMillis(300);
        when(source.cacheableDay(eq(3L),eq(day),eq(2),any())).thenReturn(new ReservationAvailabilityService.CacheableDay(response(3L,day),deadline));
        cache.get(3,day,2);
        clock.set(deadline);
        cache.get(3,day,2);
        verify(source,times(2)).cacheableDay(eq(3L),eq(day),eq(2),any());
    }

    @Test void alreadyExpiredResultIsNotKept() {
        redisDown();
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(new ReservationAvailabilityService.CacheableDay(response(1L,day),clock.instant()));
        cache.get(1,day,2);
        cache.get(1,day,2);
        verify(source,times(2)).cacheableDay(eq(1L),eq(day),eq(2),any());
    }

    @Test void sharedRedisResultsNeverReachTheLocalCopy() {
        when(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class)).thenReturn(true);
        cache.startTracking();
        var session=new RedisEndpoint.Session(UUID.randomUUID(),commands);
        doAnswer(call->((Function)call.getArgument(0)).apply(session)).when(redis).use(any());
        when(commands.eval(anyString(),eq(ScriptOutputType.MULTI),any(String[].class),any(String[].class))).thenReturn(List.of("pinned",""));
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(twoSeconds(response(1L,day)));
        cache.get(1,day,2); // computed and written to Redis
        reset(redis);
        when(redis.use(any())).thenThrow(new RedisException("disconnected"));
        cache.get(1,day,2);
        verify(source,times(2)).cacheableDay(eq(1L),eq(day),eq(2),any());
        assertThat(meters.find("availability.cache.local.hit").counter()).isNull();
        assertThat(meters.get("availability.cache.bypass").counter().count()).isEqualTo(1);
    }

    @Test void untrackedReadsUseTheSameLocalCopy() {
        when(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class)).thenReturn(false);
        cache.startTracking();
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(twoSeconds(response(1L,day)));
        cache.get(1,day,2);
        cache.get(1,day,2);
        verify(source,times(1)).cacheableDay(eq(1L),eq(day),eq(2),any());
        verifyNoInteractions(redis);
    }

    @Test void responsesHeavierThanTheBudgetAreNotKept() {
        redisDown();
        var slot=new AvailabilityResponse.Slot(day.atTime(12,0).atZone(SEOUL).toOffsetDateTime(),1L,true);
        var huge=new AvailabilityResponse(1L,day,2,Collections.nCopies((int)AvailabilityCache.LOCAL_SLOT_BUDGET,slot));
        when(source.cacheableDay(eq(1L),eq(day),eq(2),any())).thenReturn(twoSeconds(huge));
        cache.get(1,day,2);
        cache.get(1,day,2);
        verify(source,times(2)).cacheableDay(eq(1L),eq(day),eq(2),any());
    }

    @Test void defaultPermitsAreAThirdOfTheHikariPool() {
        assertThat(AvailabilityCache.derivedPermits(pool(12))).isEqualTo(4);
        assertThat(AvailabilityCache.derivedPermits(pool(4))).isEqualTo(1);
        assertThat(AvailabilityCache.derivedPermits(pool(2))).isEqualTo(1);
        assertThat(AvailabilityCache.derivedPermits(null)).isEqualTo(1);
    }

    // The dedicated read pool already isolates writes, so the whole read pool backs the permits.
    @Test void readPoolPermitsAreTheWholeReadPool() {
        assertThat(AvailabilityCache.derivedPermits(new AvailabilityReadPool.Routing(pool(8),pool(4)))).isEqualTo(4);
    }

    private static HikariDataSource pool(int size) {
        var pool=new HikariDataSource();
        pool.setMaximumPoolSize(size);
        return pool;
    }

    private void redisDown() {
        when(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class)).thenReturn(true);
        cache.startTracking();
        when(redis.use(any())).thenThrow(new RedisException("disconnected"));
    }

    private ReservationAvailabilityService.CacheableDay twoSeconds(AvailabilityResponse value) {
        return new ReservationAvailabilityService.CacheableDay(value,clock.instant().plusSeconds(2));
    }

    private static AvailabilityResponse response(long store,LocalDate date) {
        return new AvailabilityResponse(store,date,2,List.of());
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;
        MutableClock(Instant now) { this.now=now; }
        void set(Instant at) { now=at; }
        void advance(Duration by) { now=now.plus(by); }
        @Override public ZoneId getZone() { return SEOUL; }
        @Override public Clock withZone(ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }
}
