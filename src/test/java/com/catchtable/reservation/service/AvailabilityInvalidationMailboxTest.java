package com.catchtable.reservation.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class AvailabilityInvalidationMailboxTest {
    private final long first = -Math.abs(UUID.randomUUID().getMostSignificantBits());
    private final long second = first + 1;
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;

    void dirty(long store, String scope) {
        db.queryForList("SELECT dirty_availability(?,?)",store,scope);
    }

    @AfterEach void clean() {
        db.update("DELETE FROM availability_cache_invalidation WHERE store_id IN (?,?)",first,second);
    }

    @Test void outageCoalescesCommitsAndOldAcknowledgmentCannotRemoveNewerChanges() {
        dirty(first,"2030-01-01");
        UUID old=db.queryForObject("SELECT revision FROM availability_cache_invalidation WHERE store_id=?",UUID.class,first);
        for(int i=2;i<=65;i++) dirty(first,java.time.LocalDate.of(2030,1,1).plusDays(i).toString());
        assertThat(db.update("DELETE FROM availability_cache_invalidation WHERE revision=?",old)).isZero();
        assertThat(db.queryForList("SELECT unnest(affected_scopes) FROM availability_cache_invalidation WHERE store_id=?",String.class,first))
                .containsExactly("*");
    }

    // V62: a published row never changes again, so an app that has not read it yet still sees its dates.
    @Test void publishedRowsAreImmutableAndLaterChangesGetALaterSeq() {
        dirty(first,"2030-01-01");
        db.queryForList("SELECT publish_availability_invalidations()");
        Long published=db.queryForObject("SELECT seq FROM availability_cache_invalidation WHERE store_id=?",Long.class,first);
        assertThat(published).isNotNull();
        dirty(first,"2030-01-02");
        assertThat(db.queryForList("SELECT unnest(affected_scopes) FROM availability_cache_invalidation WHERE seq=?",String.class,published))
                .containsExactly("2030-01-01");
        assertThat(db.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id=? AND seq IS NULL",Integer.class,first)).isOne();
        db.queryForList("SELECT publish_availability_invalidations()");
        assertThat(db.queryForObject("SELECT seq FROM availability_cache_invalidation WHERE store_id=? AND '2030-01-02'=ANY(affected_scopes)",Long.class,first))
                .isGreaterThan(published);
    }

    // An open business transaction's row is published only after it commits, with a seq after everything already visible.
    @Test void uncommittedChangesArePublishedAfterTheyCommit() throws Exception {
        var written=new java.util.concurrent.CountDownLatch(1);var commit=new java.util.concurrent.CountDownLatch(1);
        try(var threads=Executors.newSingleThreadExecutor()) {
            var writer=threads.submit(()->tx.executeWithoutResult(state->{
                dirty(first,"2030-01-01");
                written.countDown();
                try {commit.await(5,TimeUnit.SECONDS);} catch(InterruptedException e){throw new IllegalStateException(e);}
            }));
            assertThat(written.await(5,TimeUnit.SECONDS)).isTrue();
            dirty(second,"2030-01-01");
            db.queryForList("SELECT publish_availability_invalidations()");
            Long seen=db.queryForObject("SELECT seq FROM availability_cache_invalidation WHERE store_id=?",Long.class,second);
            commit.countDown();
            writer.get(5,TimeUnit.SECONDS);
            assertThat(db.queryForObject("SELECT seq FROM availability_cache_invalidation WHERE store_id=?",Long.class,first)).isNull();
            db.queryForList("SELECT publish_availability_invalidations()");
            assertThat(db.queryForObject("SELECT seq FROM availability_cache_invalidation WHERE store_id=?",Long.class,first)).isGreaterThan(seen);
        }
    }

    @Test void writersTouchingStoresInOppositeOrderCanFinishIndependently() throws Exception {
        var meet = new CyclicBarrier(2);
        try(var threads=Executors.newFixedThreadPool(2)) {
            Callable<Void> clockwise = () -> { changeBoth(first,second,meet); return null; };
            var a=threads.submit(clockwise);
            var b=threads.submit(() -> {changeBoth(second,first,meet);return null;});
            a.get(8,TimeUnit.SECONDS); b.get(8,TimeUnit.SECONDS);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id IN (?,?)",Integer.class,first,second))
                .isBetween(2,4);
    }

    @Test void fourContinuousWritersUseAtMostFourLogicalRows() throws Exception {
        var start=new CyclicBarrier(4);
        try(var threads=Executors.newFixedThreadPool(4)) {
            var tasks=new java.util.ArrayList<java.util.concurrent.Future<?>>();
            for(int i=0;i<4;i++) tasks.add(threads.submit(()->{
                start.await(4,TimeUnit.SECONDS);
                for(int j=0;j<100;j++) dirty(first,java.time.LocalDate.of(2030,1,1).plusDays(j).toString());
                return null;
            }));
            for(var task:tasks) task.get(15,TimeUnit.SECONDS);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id=?",Integer.class,first)).isBetween(1,4);
        assertThat(db.queryForObject("SELECT count(*) FROM availability_cache_invalidation WHERE store_id=? AND scope='*'",Integer.class,first)).isPositive();
    }

    private void changeBoth(long a,long b,CyclicBarrier meet) {
        tx.executeWithoutResult(state -> {
            dirty(a,"2030-01-01");
            try {meet.await(5,TimeUnit.SECONDS);} catch(Exception e){throw new IllegalStateException(e);}
            dirty(b,"2030-01-02");
        });
    }
}
