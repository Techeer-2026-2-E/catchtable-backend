package com.catchtable.waiting.service;

import com.catchtable.store.repository.StoreRepository;
import com.catchtable.waiting.dto.WaitingLane;
import com.catchtable.waiting.repository.ReceiptWorkRepository;
import com.catchtable.waiting.repository.WaitingRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 묶음 발급(waiting.dispatch.bulk.enabled)이 건별 저장과 같은 행·이력·점주 갱신을 남기고, 실패하면 한 건씩 진행하는지 본다.
@SpringBootTest
class BulkReceiptRegistrationTest {
    @Autowired JdbcTemplate db;
    @Autowired TransactionTemplate tx;
    @Autowired ReceiptWorkRepository work;
    @Autowired StoreRepository stores;
    @Autowired WaitingRepository waitingRows;
    @Autowired WaitingService waitings;
    @Autowired Clock clock;
    @Autowired ReceiptRegistration defaultBean;
    final List<Long> stores_ = new ArrayList<>(), members = new ArrayList<>();

    record Lane(WaitingLane lane, List<Long> members, List<UUID> receipts) {}

    // 영수증 n건(접수 순서 1..n)
    Lane lane(int n) {
        long owner = member();
        long store = db.queryForObject("""
                INSERT INTO store(owner_id,name,category,address,waiting_available,reservation_duration_minutes,reservation_slot_minutes,arrival_grace_minutes)
                VALUES (?,'bulk','KOREAN','bulk',false,90,30,10) RETURNING id
                """, Long.class, owner);
        stores_.add(store);
        var lane = new WaitingLane(store, LocalDate.of(2030, 1, 1));
        db.update("INSERT INTO waiting_intake_day(store_id,received_date,capacity,pending_count,last_sequence) VALUES(?,?,?,?,?)",
                store, lane.day(), n, n, n);
        var ms = new ArrayList<Long>();
        var ids = new ArrayList<UUID>();
        for (int i = 1; i <= n; i++) {
            long m = member();
            UUID id = UUID.randomUUID();
            db.update("""
                    INSERT INTO waiting_receipt(member_id,receipt_id,store_id,received_date,intake_sequence,party_count,accepted_at)
                    VALUES(?,?,?,?,?,?,now())
                    """, m, id, store, lane.day(), i, 1 + i % 4);
            ms.add(m);
            ids.add(id);
        }
        return new Lane(lane, ms, ids);
    }

    long member() {
        long id = db.queryForObject("INSERT INTO member(name,phone,user_type) VALUES ('bulk','000','CUSTOMER') RETURNING id", Long.class);
        members.add(id);
        return id;
    }

    @Autowired org.springframework.context.ApplicationEventPublisher events;

    ReceiptRegistration registration(boolean bulk) {
        return registration(bulk, false);
    }

    ReceiptRegistration registration(boolean bulk, boolean notify) {
        return new ReceiptRegistration(work, stores, waitingRows, waitings, clock, 5000, 1800, bulk, notify, events, 1000, new io.micrometer.core.instrument.simple.SimpleMeterRegistry());
    }

    // 회원별 번호 발급 알림(알림함, NOTIFY 작업) 건수
    List<Integer> notices(Lane l) {
        var result = new ArrayList<Integer>();
        for (long m : l.members()) {
            result.add(db.queryForObject("SELECT count(*) FROM notification WHERE member_id=? AND type='WAITING_REGISTERED'", Integer.class, m)
                    + 10 * db.queryForObject("SELECT count(*) FROM notification_job WHERE member_id=? AND kind='NOTIFY' AND event_type='WAITING_REGISTERED'", Integer.class, m));
        }
        return result;
    }

    boolean complete(ReceiptRegistration r, Lane l, int limit) {
        var claim = tx.execute(s -> r.claimPrefix(l.lane(), null, limit)).orElseThrow();
        return Boolean.TRUE.equals(tx.execute(s -> r.complete(claim)));
    }

    List<Integer> numbers(Lane l) {
        var result = new ArrayList<Integer>();
        for (int i = 0; i < l.receipts().size(); i++) {
            var view = registration(false).view(l.members().get(i), l.receipts().get(i));
            result.add("REGISTERED".equals(view.status()) ? view.waitNumber() : null);
        }
        return result;
    }

    // 회원 id를 뺀 모양: 번호, 행 값, 이력 종류·키·스냅샷(actorId가 그 행의 회원인지 포함)
    List<Map<String, Object>> shape(Lane l) {
        return db.queryForList("""
                SELECT w.wait_number,w.queue_order,w.party_count,w.status,w.version,w.call_count,w.recall_count,w.defer_count,
                       e.event_type,e.source_type,e.event_key='waiting:'||w.id||':registered' AS key_ok,
                       e.source_id=w.id::text AS source_ok,(e.details->>'actorId')::bigint=w.member_id AS actor_ok,
                       e.details-'actorId' AS details
                FROM waiting w LEFT JOIN waiting_event e ON e.waiting_id=w.id
                WHERE w.store_id=? ORDER BY w.wait_number
                """, l.lane().storeId());
    }

    int refreshJobs(Lane l) {
        return db.queryForObject("SELECT count(*) FROM notification_job WHERE kind='REFRESH' AND store_id=?", Integer.class, l.lane().storeId());
    }

    @AfterEach
    void cleanup() {
        for (long store : stores_) {
            db.update("DELETE FROM notification_job WHERE store_id=?", store);
            db.update("DELETE FROM waiting_receipt WHERE store_id=?", store);
            db.update("DELETE FROM waiting_intake_day WHERE store_id=?", store);
            db.update("DELETE FROM waiting_event WHERE waiting_id IN (SELECT id FROM waiting WHERE store_id=?)", store);
            db.update("DELETE FROM waiting WHERE store_id=?", store);
            db.update("DELETE FROM store WHERE id=?", store);
        }
        for (long m : members) {
            db.update("DELETE FROM notification WHERE member_id=?", m);
            db.update("DELETE FROM notification_job WHERE member_id=?", m);
            db.update("DELETE FROM member WHERE id=?", m);
        }
    }

    @Test
    void theSwitchIsOffByDefault() {
        var l = lane(3);
        assertThat(complete(defaultBean, l, 3)).isTrue();
        assertThat(numbers(l)).containsExactly(1, 2, 3);
        assertThat(notices(l)).containsOnly(0); // W1 스위치도 기본 꺼짐
        assertThat(db.queryForObject("SELECT count(*) FROM waiting_event e JOIN waiting w ON w.id=e.waiting_id WHERE w.store_id=?",
                Integer.class, l.lane().storeId())).isEqualTo(3);
    }

    @Test
    void bulkWritesTheSameRowsHistoryAndRefreshAsRowByRow() {
        var legacy = lane(6);
        var bulk = lane(6);
        assertThat(complete(registration(false), legacy, 6)).isTrue();
        assertThat(complete(registration(true), bulk, 6)).isTrue();

        assertThat(numbers(bulk)).containsExactly(1, 2, 3, 4, 5, 6).isEqualTo(numbers(legacy));
        var shape = shape(bulk);
        assertThat(shape).isEqualTo(shape(legacy)).hasSize(6);
        assertThat(shape).allSatisfy(row -> {
            assertThat(row.get("event_type")).isEqualTo("REGISTERED");
            assertThat(row).containsEntry("key_ok", true).containsEntry("source_ok", true).containsEntry("actor_ok", true);
        });
        assertThat(refreshJobs(bulk)).isEqualTo(refreshJobs(legacy)).isOne();
        assertThat(db.queryForObject("SELECT pending_count FROM waiting_intake_day WHERE store_id=?",
                Integer.class, bulk.lane().storeId())).isZero();
    }

    @Test
    void consecutiveBatchesContinueNumberingWithoutGapsOrDuplicates() {
        var l = lane(10);
        var bulk = registration(true);
        assertThat(complete(bulk, l, 4)).isTrue();
        assertThat(complete(bulk, l, 4)).isTrue();
        assertThat(complete(bulk, l, 4)).isTrue();
        assertThat(numbers(l)).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 10);
        assertThat(db.queryForObject("SELECT count(DISTINCT member_id) FROM waiting WHERE store_id=?",
                Integer.class, l.lane().storeId())).isEqualTo(10);
    }

    @Test
    void aFailingBatchRollsBackAndFallsBackOneByOneInOrder() {
        // 3번째 회원의 행 저장이 실패하도록 이 테스트 동안만 트리거를 둔다(예: 뒤쪽 회원의 제약 위반).
        var l = lane(4);
        db.execute("CREATE FUNCTION bulk_test_reject() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.member_id=" + l.members().get(2) + " THEN RAISE EXCEPTION 'rejected by test'; END IF; RETURN NEW; END $$");
        db.execute("CREATE TRIGGER bulk_test_reject BEFORE INSERT ON waiting FOR EACH ROW EXECUTE FUNCTION bulk_test_reject()");
        try {
            var bulk = registration(true);
            var claim = tx.execute(s -> bulk.claimPrefix(l.lane(), null, 4)).orElseThrow();
            assertThatThrownBy(() -> tx.execute(s -> bulk.complete(claim))).isInstanceOf(RuntimeException.class);
            assertThat(db.queryForObject("SELECT count(*) FROM waiting WHERE store_id=?", Integer.class, l.lane().storeId())).isZero();

            // WaitingDispatch.advance와 같은 대체 경로: 맨 앞 한 건만 건별 저장하고 나머지는 다시 대기
            assertThat(tx.<Boolean>execute(s -> bulk.completeFirstAndReleaseRemainder(claim))).isTrue();
            assertThat(numbers(l)).containsExactly(1, null, null, null);
            var next = tx.execute(s -> bulk.claimPrefix(l.lane(), null, 4)).orElseThrow();
            assertThat(next.rows()).hasSize(3);
            assertThatThrownBy(() -> tx.execute(s -> bulk.complete(next))).isInstanceOf(RuntimeException.class);
            assertThat(tx.<Boolean>execute(s -> bulk.completeFirstAndReleaseRemainder(next))).isTrue();
            assertThat(numbers(l)).containsExactly(1, 2, null, null);
            assertThat(db.queryForObject("SELECT count(*) FROM waiting_event e JOIN waiting w ON w.id=e.waiting_id "
                    + "WHERE w.store_id=? AND e.event_type='REGISTERED'", Integer.class, l.lane().storeId())).isEqualTo(2);
        } finally {
            db.execute("DROP TRIGGER bulk_test_reject ON waiting");
            db.execute("DROP FUNCTION bulk_test_reject()");
        }
    }

    @Test
    void eachQueuedReceiptGetsExactlyOneIssuedNoticeInBothWritePaths() throws Exception {
        var legacy = lane(5);
        var bulk = lane(5);
        assertThat(complete(registration(false, true), legacy, 5)).isTrue();
        assertThat(complete(registration(true, true), bulk, 5)).isTrue();
        assertThat(notices(legacy)).containsOnly(11);
        assertThat(notices(bulk)).containsOnly(11);
        // 본문: 대기표 id와 번호, 알림함 문구
        var payload = new com.fasterxml.jackson.databind.ObjectMapper().readTree(db.queryForObject(
                "SELECT payload::text FROM notification_job WHERE member_id=? AND kind='NOTIFY'", String.class, bulk.members().get(2)));
        assertThat(payload.get("type").asText()).isEqualTo("WAITING_REGISTERED");
        assertThat(payload.at("/payload/receiptId").asText()).isEqualTo(bulk.receipts().get(2).toString());
        assertThat(payload.at("/payload/waitNumber").asInt()).isEqualTo(3);
        assertThat(payload.at("/payload/status").asText()).isEqualTo("REGISTERED");
        assertThat(payload.get("targetId").asLong()).isEqualTo(registration(false).view(bulk.members().get(2), bulk.receipts().get(2)).waitingId());
        assertThat(db.queryForObject("SELECT message FROM notification WHERE member_id=?", String.class, bulk.members().get(2)))
                .isEqualTo("bulk 웨이팅 3번이 발급되었습니다.");
    }

    @Test
    void theImmediateSingleClaimAnswers201AndIsNotNotified() {
        var l = lane(1);
        var r = registration(false, true);
        var claim = tx.execute(s -> r.claim(l.lane(), l.receipts().getFirst())).orElseThrow();
        assertThat(tx.<Boolean>execute(s -> r.complete(claim))).isTrue();
        assertThat(numbers(l)).containsExactly(1);
        assertThat(notices(l)).containsOnly(0);
    }

    @Test
    void aRolledBackBatchLeavesNoNoticeAndTheFallbackNotifiesOncePerNumber() {
        var l = lane(4);
        db.execute("CREATE FUNCTION bulk_test_reject() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN "
                + "IF NEW.member_id=" + l.members().get(2) + " THEN RAISE EXCEPTION 'rejected by test'; END IF; RETURN NEW; END $$");
        db.execute("CREATE TRIGGER bulk_test_reject BEFORE INSERT ON waiting FOR EACH ROW EXECUTE FUNCTION bulk_test_reject()");
        try {
            var bulk = registration(true, true);
            var claim = tx.execute(s -> bulk.claimPrefix(l.lane(), null, 4)).orElseThrow();
            assertThatThrownBy(() -> tx.execute(s -> bulk.complete(claim))).isInstanceOf(RuntimeException.class);
            assertThat(notices(l)).containsOnly(0);
            assertThat(tx.<Boolean>execute(s -> bulk.completeFirstAndReleaseRemainder(claim))).isTrue();
            var next = tx.execute(s -> bulk.claimPrefix(l.lane(), null, 4)).orElseThrow();
            assertThatThrownBy(() -> tx.execute(s -> bulk.complete(next))).isInstanceOf(RuntimeException.class);
            assertThat(tx.<Boolean>execute(s -> bulk.completeFirstAndReleaseRemainder(next))).isTrue();
            assertThat(numbers(l)).containsExactly(1, 2, null, null);
            assertThat(notices(l)).containsExactly(11, 11, 0, 0);
        } finally {
            db.execute("DROP TRIGGER bulk_test_reject ON waiting");
            db.execute("DROP FUNCTION bulk_test_reject()");
        }
    }
}
