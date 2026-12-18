package com.catchtable.reservation.service;

import com.catchtable.global.config.AvailabilityReadPool;
import com.catchtable.global.exception.BusinessException;
import com.catchtable.global.exception.ErrorCode;
import com.catchtable.global.redis.RedisEndpoint;
import com.catchtable.reservation.dto.AvailabilityResponse;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.github.benmanes.caffeine.cache.Expiry;
import com.zaxxer.hikari.HikariDataSource;
import org.springframework.jdbc.support.SqlArrayValue;
import io.lettuce.core.RedisException;
import io.lettuce.core.ScriptOutputType;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;

/** Orchestrate outside JPA's transaction. Followers and over-capacity bypasses never obtain a DB connection. */
@Service
public class AvailabilityCache {
    // About 26MB (measured ~100B per slot). Entries live at most 2s, so the bound only matters while keys flood an outage.
    static final long LOCAL_SLOT_BUDGET=260_000;
    private record Query(long store,LocalDate date,int party) {}
    private record Local(AvailabilityResponse value,Instant expiresAt) {}
    private record Flight(Query query,String versionedKey) {}
    private record Lookup(String key,String json,long ttl) {}
    private record Dirty(long store,String[] scopes,UUID revision) {}
    private record Published(long store,String[] scopes,long seq) {}
    private static final String LOOKUP="""
            local function marker(key,seed)
              local value=redis.call('GET',key)
              if not value then redis.call('SET',key,seed,'EX',86400); value=seed end
              return value
            end
            local key=ARGV[1]..marker(KEYS[1],ARGV[2])..':'..marker(KEYS[2],ARGV[3])..':'..marker(KEYS[3],ARGV[4])
            return {key,redis.call('GET',key) or '',redis.call('PTTL',key)}
            """;
    private final RedisEndpoint redis;
    private final ReservationAvailabilityService source;
    private final ObjectMapper json;
    private final ObjectReader cachedJson;
    private final String instance=UUID.randomUUID().toString();
    private final java.util.concurrent.atomic.AtomicLong nonces=new java.util.concurrent.atomic.AtomicLong();
    private final JdbcTemplate db;
    private final MeterRegistry metrics;
    private final Clock clock;
    private final String prefix;
    private final Semaphore bypass;
    private final Duration bypassWait;
    // Off: only DB-direct results live here and only DB-direct reads consult it. Local-first: every read checks it before Redis.
    private final Cache<Query,Local> local;
    private final boolean enabled;
    private final boolean localFirst;
    // Last published invalidation this app applied to its local copy. Starts at 0: the first drain replays the retained rows.
    private volatile long localSeen;
    // Per store, the newest invalidation applied to the local copy. A value computed or fetched before that change can
    // be remembered after the eviction ran; these let remember() notice and drop it. Kept 10s, then summarised below.
    private record Evicted(long seq,Instant at) {}
    private final ConcurrentHashMap<Long,Evicted> evictedStores=new ConcurrentHashMap<>();
    private volatile long forgottenThrough;
    // Redis outage only: an expired local copy may still answer for this long while one background refresh per key runs.
    private final Duration staleFor;
    // When this app last finished reading the invalidation feed. Stale copies are served only while it is current.
    private volatile Instant localCurrentAt;
    private final java.util.Set<Query> refreshing=ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.Executor refresher=java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
    // After this app replaces the namespace (every Redis value is gone), cache misses also take a DB permit for this long.
    private final Duration recoveryGuard;
    private volatile Instant recoveringUntil;
    private volatile boolean tracking;
    private UUID connectionGeneration;
    private final ConcurrentHashMap<Flight,CompletableFuture<AvailabilityResponse>> flights=new ConcurrentHashMap<>();

    public AvailabilityCache(@Qualifier("availabilityRedis") RedisEndpoint redis,ReservationAvailabilityService source,
            ObjectMapper json,JdbcTemplate db,MeterRegistry metrics,Clock clock,
            @Value("${availability.cache.enabled:false}") boolean enabled,
            @Value("${availability.cache.prefix:ct:availability:}") String prefix,
            @Value("${availability.cache.db-permits:0}") int permits,
            @Value("${availability.cache.db-wait:100ms}") Duration bypassWait,
            DataSource pool,
            @Value("${availability.cache.local-first.enabled:false}") boolean localFirst,
            @Value("${availability.cache.stale-on-outage.enabled:false}") boolean staleOnOutage,
            @Value("${availability.cache.stale-on-outage.max-stale:5s}") Duration maxStale,
            @Value("${availability.cache.recovery-guard.enabled:false}") boolean recoveryGuardEnabled,
            @Value("${availability.cache.recovery-guard.duration:5s}") Duration recoveryGuard) {
        // Only the local-first feed removes invalidated copies, so without it an expired copy could be a deleted one.
        if(staleOnOutage && !localFirst) throw new IllegalArgumentException("stale-on-outage requires availability.cache.local-first.enabled");
        if(maxStale.isNegative()) throw new IllegalArgumentException("Stale window must not be negative");
        this.staleFor=staleOnOutage ? maxStale : Duration.ZERO;
        if(recoveryGuard.isNegative()) throw new IllegalArgumentException("Recovery guard must not be negative");
        this.recoveryGuard=recoveryGuardEnabled ? recoveryGuard : Duration.ZERO;
        if(recoveryGuardEnabled) io.micrometer.core.instrument.Gauge.builder("availability.cache.recovery.active",this,c->c.recovering() ? 1 : 0)
                .description("1 while cache misses on this app need a DB permit after a namespace replacement").register(metrics);
        if(permits<0) throw new IllegalArgumentException("Cache bypass permits must be 0 (derive from the pool) or positive");
        if(bypassWait.isNegative()) throw new IllegalArgumentException("Cache bypass wait must not be negative");
        this.redis=redis;this.source=source;this.json=json;this.db=db;this.metrics=metrics;this.clock=clock;
        this.cachedJson=json.readerFor(AvailabilityResponse.class).without(DeserializationFeature.ADJUST_DATES_TO_CONTEXT_TIME_ZONE);
        this.enabled=enabled;this.prefix=prefix;this.localFirst=localFirst;
        // Fair, so a caller that already waited is not overtaken by new arrivals and rejected at the deadline.
        this.bypass=new Semaphore(permits>0 ? permits : derivedPermits(pool),true);
        this.bypassWait=bypassWait;
        this.local=Caffeine.newBuilder().executor(Runnable::run)
                .maximumWeight(LOCAL_SLOT_BUDGET).weigher((Query q,Local v)->v.value().slots().size()+1)
                .expireAfter(new Expiry<Query,Local>() {
                    @Override public long expireAfterCreate(Query q,Local v,long now) {
                        return Math.max(0,Duration.between(clock.instant(),v.expiresAt().plus(staleFor)).toNanos());
                    }
                    @Override public long expireAfterUpdate(Query q,Local v,long now,long left) { return expireAfterCreate(q,v,now); }
                    @Override public long expireAfterRead(Query q,Local v,long now,long left) { return left; }
                }).build();
    }

    // A third of the pool: the rest stays for reservation, waiting and payment writes that need it during the same outage.
    // With the dedicated read pool, writes are isolated by the pool itself, so the whole read pool serves this path.
    static int derivedPermits(DataSource pool) {
        if(pool instanceof AvailabilityReadPool.Routing routing) return routing.readPool().getMaximumPoolSize();
        try {
            if(pool!=null && pool.isWrapperFor(HikariDataSource.class))
                return Math.max(1,pool.unwrap(HikariDataSource.class).getMaximumPoolSize()/3);
        } catch(SQLException unknown) { /* fall through */ }
        return 1;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void startTracking() {
        if(enabled) {
            tracking=Boolean.TRUE.equals(db.queryForObject("SELECT enable_availability_tracking()",Boolean.class));
        }
    }

    private synchronized void prepare(RedisEndpoint.Session session) {
        if(!session.generation().equals(connectionGeneration)) {
            session.commands().set(prefix+"namespace",UUID.randomUUID().toString());
            connectionGeneration=session.generation();
            if(!recoveryGuard.isZero()) recoveringUntil=clock.instant().plus(recoveryGuard);
        }
    }

    private record Read(AvailabilityResponse value,String wire) {}

    public AvailabilityResponse get(long store,LocalDate date,int party) {
        return read(store,date,party).value();
    }

    public Object httpBody(long store,LocalDate date,int party) {
        Read result=read(store,date,party);
        return result.wire()==null ? result.value() : result.wire();
    }

    private Read read(long store,LocalDate date,int party) {
        if(!enabled) return new Read(AvailabilityReadPool.read(()->source.getAvailability(store,date,party)),null);
        if(party<1) return new Read(source.getAvailability(store,date,party),null); // same 400 as the uncached path
        Query query=new Query(store,date,party);
        long seen=localSeen; // before any read, so every change this value may miss is newer than it
        if(localFirst) {
            Local cached=fresh(query);
            if(cached!=null) {
                metrics.counter("availability.cache.local.hit").increment();
                return new Read(cached.value(),null);
            }
            metrics.counter("availability.cache.local.miss").increment();
        }
        if(!tracking) return new Read(compute(query,null),null);
        Lookup lookup;
        Instant asked=clock.instant();
        try {
            lookup=redis.use(s->{
                prepare(s);
                String base=prefix+"s:"+store+":";
                String seed=nonce();
                List<Object> values=s.commands().eval(LOOKUP,ScriptOutputType.MULTI,
                        new String[]{prefix+"namespace",base+"*",base+date},
                        base+date+":"+party+":",seed+"n",seed+"s",seed+"d");
                return new Lookup((String)values.get(0),(String)values.get(1),
                        values.size()>2 && values.get(2) instanceof Long ttl ? ttl : -1);
            });
        } catch(RedisException down) {
            Local old=staleFor.isZero() ? null : servableStale(query);
            if(old!=null) {
                metrics.counter("availability.cache.stale.served").increment();
                refreshInBackground(query);
                return new Read(old.value(),null);
            }
            return new Read(compute(query,null),null);
        }
        if(!lookup.json().isEmpty()) {
            try {
                AvailabilityResponse value=cachedJson.readValue(lookup.json());
                if(value!=null && value.storeId()!=null && value.storeId()==store && date.equals(value.date()) && value.partySize()==party && value.slots()!=null) {
                    metrics.counter("availability.cache.hit").increment();
                    // TTL was read after `asked`, so the copy never outlives the Redis value.
                    if(localFirst && lookup.ttl()>0) remember(query,value,asked.plusMillis(lookup.ttl()),seen);
                    return new Read(value,lookup.json());
                }
            } catch(JsonProcessingException bad) {
                metrics.counter("availability.cache.invalid").increment();
            }
        }
        return new Read(compute(query,lookup.key()),null);
    }

    private AvailabilityResponse compute(Query query,String key) { return compute(query,key,false); }

    private AvailabilityResponse compute(Query query,String key,boolean background) {
        if(key==null && !localFirst) {
            Local cached=fresh(query);
            if(cached!=null) {
                metrics.counter("availability.cache.local.hit").increment();
                return cached.value();
            }
            metrics.counter("availability.cache.local.miss").increment();
        }
        var flight=new Flight(query,key);
        var result=new CompletableFuture<AvailabilityResponse>();
        var leader=flights.putIfAbsent(flight,result);
        if(leader!=null) {
            metrics.counter("availability.cache.join").increment();
            try {
                return leader.get(5,TimeUnit.SECONDS);
            } catch(InterruptedException e) {
                Thread.currentThread().interrupt();
                throw busy(background);
            } catch(TimeoutException e) {
                throw busy(background);
            } catch(ExecutionException e) {
                if(e.getCause() instanceof RuntimeException cause) throw cause;
                if(e.getCause() instanceof Error cause) throw cause;
                throw new CompletionException(e.getCause());
            }
        }
        long seen=localSeen; // before the DB snapshot, so every change it may miss is newer than it
        boolean permit=false;
        try {
            AvailabilityResponse value;
            // The same permits as the outage path: both draw on one read pool, so one count keeps it below its size.
            boolean guarded=key!=null && recovering();
            if(key==null || guarded) {
                try {
                    permit=bypass.tryAcquire(bypassWait.toNanos(),TimeUnit.NANOSECONDS);
                } catch(InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                if(guarded) metrics.counter("availability.cache.recovery.limited",
                        "outcome",permit ? "permitted" : "rejected").increment();
                if(!permit) throw busy(background);
            }
            if(key==null) {
                metrics.counter("availability.cache.bypass").increment();
                var day=AvailabilityReadPool.read(()->source.cacheableDay(query.store(),query.date(),query.party(),clock.instant()));
                value=day.response();
                remember(query,value,day.expiresAt(),seen);
            } else {
                Instant start=clock.instant();
                metrics.counter("availability.cache.compute").increment();
                var day=AvailabilityReadPool.read(()->source.cacheableDay(query.store(),query.date(),query.party(),start));
                value=day.response();
                if(localFirst) remember(query,value,day.expiresAt(),seen);
                if(clock.instant().isBefore(day.expiresAt())) {
                    try {
                        String body=json.writeValueAsString(value);
                        redis.use(s->{
                            prepare(s);
                            long left=day.expiresAt().toEpochMilli()-clock.millis();
                            return s.commands().eval("""
                                    local t=redis.call('TIME')
                                    local ttl=math.min(tonumber(ARGV[2]),tonumber(ARGV[3])-t[1]*1000-math.floor(t[2]/1000))
                                    if ttl>0 then redis.call('SET',KEYS[1],ARGV[1],'PX',ttl) end
                                    return ttl
                                    """,ScriptOutputType.INTEGER,new String[]{key},body,Long.toString(Math.min(2000,left)),
                                    Long.toString(day.expiresAt().toEpochMilli()));
                        });
                    } catch(RedisException | JsonProcessingException error) {
                        metrics.counter("availability.cache.write.failure").increment();
                    }
                }
            }
            result.complete(value);
            return value;
        } catch(RuntimeException | Error e) {
            result.completeExceptionally(e);
            throw e;
        } finally {
            if(permit) bypass.release();
            flights.remove(flight,result);
        }
    }

    boolean recovering() {
        Instant until=recoveringUntil;
        return until!=null && clock.instant().isBefore(until);
    }

    private Local fresh(Query query) {
        Local cached=local.getIfPresent(query);
        return cached!=null && clock.instant().isBefore(cached.expiresAt()) ? cached : null;
    }

    private void remember(Query query,AvailabilityResponse value,Instant expiresAt,long seen) {
        if(!clock.instant().isBefore(expiresAt)) return;
        Local copy=new Local(value,expiresAt);
        local.put(query,copy);
        // Checked after the put: either this sees the eviction's record, or that eviction's removal runs after the put.
        if(invalidatedSince(query.store(),seen)) local.asMap().remove(query,copy);
    }

    private boolean invalidatedSince(long store,long seen) {
        if(seen<forgottenThrough) return true; // too old to tell which stores changed since: do not keep it
        Evicted last=evictedStores.get(store);
        return last!=null && last.seq()>seen;
    }

    boolean cachedLocally(long store,LocalDate date,int party) { return fresh(new Query(store,date,party))!=null; }

    // Expired but within the stale window, and the invalidation feed was read within the last second. An invalidated copy
    // has been removed, and remember() drops values read before a change it already applied, so neither comes back
    // here. What remains is the feed's own delay (~0.1s, as with local-first).
    private Local servableStale(Query query) {
        Local cached=local.getIfPresent(query);
        Instant now=clock.instant(),current=localCurrentAt;
        if(cached==null || current==null || now.isAfter(current.plusSeconds(1))) return null;
        return now.isBefore(cached.expiresAt().plus(staleFor)) ? cached : null;
    }

    // Same permit, wait and read pool as a foreground DB computation, on its own thread so the request is not held.
    private void refreshInBackground(Query query) {
        if(!refreshing.add(query)) return;
        try {
            refresher.execute(()->{
                try {
                    compute(query,null,true);
                    metrics.counter("availability.cache.stale.refresh").increment();
                } catch(RuntimeException failed) {
                    metrics.counter("availability.cache.stale.refresh.failure").increment();
                } finally {
                    refreshing.remove(query);
                }
            });
        } catch(java.util.concurrent.RejectedExecutionException closed) {
            refreshing.remove(query);
        }
    }

    // A failed background refresh is not a 503: the caller already got the stale copy.
    private BusinessException busy(boolean background) {
        if(!background) metrics.counter("availability.cache.busy").increment();
        return new BusinessException(ErrorCode.AVAILABILITY_BUSY);
    }

    private String nonce() { return instance+"-"+Long.toUnsignedString(nonces.incrementAndGet(),36); }

    // Even if every cache reader is disabled or disconnected, expired slot data cannot accumulate an unlimited outbox.
    @Scheduled(fixedDelayString="${availability.cache.cleanup-ms:10000}",scheduler="waitingReceiptScheduler")
    public void discardObsoleteEvents() {
        db.update("""
                UPDATE availability_cache_invalidation SET visible_since=clock_timestamp()
                WHERE revision IN (SELECT revision FROM availability_cache_invalidation WHERE visible_since IS NULL
                    ORDER BY changed_at LIMIT 4096 FOR UPDATE SKIP LOCKED)
                """);
        // Local-first keeps published rows for every app, so a busy 10s can leave more than one batch.
        while(db.update("""
                DELETE FROM availability_cache_invalidation WHERE revision IN (
                    SELECT revision FROM availability_cache_invalidation
                    WHERE visible_since<clock_timestamp()-interval '30 seconds' LIMIT 4096 FOR UPDATE SKIP LOCKED)
                """)==4096) { /* next batch */ }
    }

    @Scheduled(fixedDelayString="${availability.cache.invalidation-delay-ms:100}",scheduler="waitingReceiptScheduler")
    public void drain() {
        if(!enabled) return;
        if(!tracking) { startTracking(); if(!tracking) return; }
        if(localFirst) db.execute("SELECT publish_availability_invalidations()");
        try {
            redis.use(s->{
                prepare(s);
                if(localFirst) markPublished(s); else markAndDelete(s);
                return true;
            });
        } catch(RedisException down) {
            metrics.counter("availability.cache.invalidation.retry").increment();
        }
        // After the Redis markers, so a read right after the eviction does not refill from the old generation.
        if(localFirst) evictLocal();
    }

    private void markAndDelete(RedisEndpoint.Session s) {
        var dirty=db.query("""
                SELECT store_id,coalesce(affected_scopes,ARRAY[scope]),revision
                FROM availability_cache_invalidation ORDER BY changed_at LIMIT 128
                """,(r,i)->new Dirty(r.getLong(1),(String[])r.getArray(2).getArray(),r.getObject(3,UUID.class)));
        if(!dirty.isEmpty()) {
            mark(s,dirty.stream().map(d->new Published(d.store(),d.scopes(),0)).toList());
            db.update("""
                    DELETE FROM availability_cache_invalidation WHERE revision IN (
                        SELECT revision FROM availability_cache_invalidation WHERE revision=ANY(?) FOR UPDATE SKIP LOCKED)
                    """,
                    new SqlArrayValue("uuid",dirty.stream().map(Dirty::revision).toArray()));
        }
    }

    // One shared position for every app: whoever drains first marks the change, the others find nothing new.
    private void markPublished(RedisEndpoint.Session s) {
        Long from=db.queryForObject("SELECT seq FROM availability_cache_cursor WHERE consumer='redis'",Long.class);
        var rows=published(from,128);
        if(!rows.isEmpty()) {
            mark(s,rows);
            db.update("UPDATE availability_cache_cursor SET seq=greatest(seq,?) WHERE consumer='redis'",rows.getLast().seq());
        }
    }

    private void mark(RedisEndpoint.Session s,List<Published> dirty) {
        var scopes=dirty.stream().flatMap(d -> java.util.Arrays.stream(d.scopes())
                .map(scope -> prefix+"s:"+d.store()+":"+scope)).distinct().toArray(String[]::new);
        String[] generations=java.util.Arrays.stream(scopes).map(k->nonce()).toArray(String[]::new);
        s.commands().eval("for i,k in ipairs(KEYS) do redis.call('SET',k,ARGV[i],'EX',86400) end return 1",
                ScriptOutputType.INTEGER,scopes,generations);
    }

    private List<Published> published(long after,int limit) {
        return db.query("""
                SELECT store_id,coalesce(affected_scopes,ARRAY[scope]),seq FROM availability_cache_invalidation
                WHERE seq>? ORDER BY seq LIMIT ?
                """,(r,i)->new Published(r.getLong(1),(String[])r.getArray(2).getArray(),r.getLong(3)),after,limit);
    }

    private void evictLocal() {
        Instant asOf=clock.instant();
        List<Published> rows;
        do {
            rows=published(localSeen,1024);
            if(rows.isEmpty()) break;
            var dates=new java.util.HashMap<Long,java.util.Set<String>>();
            for(var row:rows) {
                dates.computeIfAbsent(row.store(),k->new java.util.HashSet<>()).addAll(List.of(row.scopes()));
                evictedStores.put(row.store(),new Evicted(row.seq(),asOf)); // rows are in seq order, so the last one stays
            }
            // After recording the stores, so a remember() racing with this pass is caught by one side or the other.
            local.asMap().keySet().removeIf(q->{
                var scopes=dates.get(q.store());
                return scopes!=null && (scopes.contains("*") || scopes.contains(q.date().toString()));
            });
            localSeen=rows.getLast().seq();
        } while(rows.size()==1024);
        Instant forget=asOf.minusSeconds(10);
        evictedStores.entrySet().removeIf(e->{
            if(!e.getValue().at().isBefore(forget)) return false;
            forgottenThrough=Math.max(forgottenThrough,e.getValue().seq());
            return true;
        });
        localCurrentAt=asOf;
    }
}
