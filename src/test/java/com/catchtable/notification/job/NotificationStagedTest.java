package com.catchtable.notification.job;

import com.catchtable.member.entity.Member;
import com.catchtable.member.entity.UserType;
import com.catchtable.member.repository.MemberRepository;
import com.catchtable.notification.client.AlimtalkGateway;
import com.catchtable.notification.client.WebPushGateway;
import com.catchtable.notification.client.WebPushTestKeys;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import com.catchtable.notification.repository.SseEmitterRepository;
import com.catchtable.notification.service.AlimtalkDeliveryService;
import com.catchtable.payment.ReconcileTestClock;
import com.catchtable.store.entity.Store;
import com.catchtable.store.entity.StoreCategory;
import com.catchtable.store.repository.StoreRepository;
import com.catchtable.waiting.entity.Waiting;
import com.catchtable.waiting.repository.WaitingEndHistoryRepository;
import com.catchtable.waiting.repository.WaitingRepository;
import com.catchtable.waiting.service.OwnerWaitingService;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// N3 단계적 전달: SSE → 3초 → 웹 푸시 → 30초 → 호출 알림톡. 재전송(N2)과 함께 켠다
@SpringBootTest(properties = {"notification.staged.enabled=true", "notification.replay.enabled=true",
        "alimtalk.enabled=true", "alimtalk.mode=simulation", "alimtalk.initial-delay-ms=3600000",
        "waiting.expiry-interval-ms=3600000"})
@AutoConfigureMockMvc
@Import(ReconcileTestClock.Config.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class NotificationStagedTest {

    private static final WebPushTestKeys VAPID = WebPushTestKeys.generate();
    private static final WebPushTestKeys BROWSER = WebPushTestKeys.generate();
    private static final OffsetDateTime START = OffsetDateTime.parse("2030-01-21T12:00:00+09:00");

    @DynamicPropertySource
    static void vapidKeys(DynamicPropertyRegistry registry) {
        registry.add("webpush.public-key", VAPID::publicBase64);
        registry.add("webpush.private-key", VAPID::privateBase64);
    }

    @MockBean WebPushGateway push;
    @MockBean AlimtalkGateway alimtalk;
    @Autowired OwnerWaitingService waitingService;
    @Autowired AlimtalkDeliveryService alimtalkDispatcher;
    @Autowired NotificationJobWorker worker;
    @Autowired NotificationJobRepository jobs;
    @Autowired PushJobSender pushSender;
    @Autowired PushSubscriptionRepository subscriptions;
    @Autowired SseEmitterRepository connections;
    @Autowired MemberRepository members;
    @Autowired StoreRepository stores;
    @Autowired WaitingRepository waitings;
    @Autowired WaitingEndHistoryRepository histories;
    @Autowired ReconcileTestClock clock;
    @Autowired JdbcTemplate jdbc;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper mapper;
    @Autowired MeterRegistry meters;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;
    @Autowired org.springframework.context.ApplicationEventPublisher events;

    private Member owner;
    private Member customer;
    private Store store;
    private Waiting waiting;
    private SseEmitter tab;

    @BeforeEach
    void prepare() {
        clock.set(START);
        owner = members.save(Member.builder().name("점주").phone("010-0000-0001").userType(UserType.OWNER).build());
        customer = members.save(Member.builder().name("고객").phone("01000000002").userType(UserType.CUSTOMER).build());
        store = stores.save(Store.builder().owner(owner).name("단계 전달 매장").category(StoreCategory.values()[0])
                .address("서울").reservationDurationMinutes(90).reservationSlotMinutes(30).arrivalGraceMinutes(10).build());
        waiting = waitings.save(Waiting.create(customer, store, LocalDate.now(clock), 2, 1));
        subscriptions.upsert(customer.getId(), "https://fcm.googleapis.com/fcm/send/staged-" + customer.getId(),
                BROWSER.publicBase64(), "auth", OffsetDateTime.now(clock));
        when(push.send(any(), any(), any(), any())).thenReturn(WebPushGateway.Outcome.SENT);
        when(alimtalk.send(any())).thenReturn(new AlimtalkGateway.Result(AlimtalkGateway.Outcome.ACCEPTED, "m-1", null));
    }

    @AfterEach
    void clean() {
        if (tab != null) connections.delete(customer.getId(), tab);
        jdbc.update("DELETE FROM alimtalk_outbox WHERE waiting_id = ?", waiting.getId());
        histories.deleteAllInBatch();
        waitings.deleteAllInBatch();
        jdbc.update("DELETE FROM store_table WHERE store_id = ?", store.getId());
        stores.delete(store);
        members.deleteAll(List.of(customer, owner));
    }

    @Test
    void withoutAConnectionThePushGoesAtOnceAndTheAlimtalkThirtySecondsLater() throws Exception {
        double pushes = escalations("push");
        double alimtalks = escalations("alimtalk");
        call();
        var notify = awaitDone("NOTIFY");
        assertThat(notify.get("result")).isEqualTo("NO_CONNECTION");
        assertThat(notBefore("PUSH")).isEqualTo(finishedAt(notify).toInstant()); // 기다리지 않는다

        var sent = awaitDone("PUSH"); // 결과 기록이 커밋되면 PUSH 레인을 바로 깨운다 (안전망 없이)
        assertThat(sent.get("result")).isEqualTo("SENT");
        var body = org.mockito.ArgumentCaptor.forClass(byte[].class);
        verify(push).send(any(), body.capture(), any(), any());
        assertThat(mapper.readTree(new String(body.getValue(), StandardCharsets.UTF_8)).get("staged").asBoolean()).isTrue();
        assertThat(alimtalkDue()).isEqualTo(finishedAt(sent).plusSeconds(30).toInstant());

        clock.set(finishedAt(sent).plusSeconds(29));
        alimtalkDispatcher.poll();
        verify(alimtalk, never()).send(any());
        clock.set(finishedAt(sent).plusSeconds(30));
        alimtalkDispatcher.poll();
        verify(alimtalk).send(any());
        assertThat(escalations("push")).isEqualTo(pushes + 1);
        assertThat(escalations("alimtalk")).isEqualTo(alimtalks + 1);
    }

    @Test
    void anAckWithinThreeSecondsOfTheSseEventCancelsThePushAndTheAlimtalk() throws Exception {
        connect();
        call();
        var notify = awaitDone("NOTIFY");
        assertThat(notify.get("result")).isEqualTo("SENT");
        assertThat(notBefore("PUSH")).isEqualTo(finishedAt(notify).plusSeconds(3).toInstant());

        clock.set(finishedAt(notify).plusSeconds(2));
        ack(customer.getId(), "SSE").andExpect(status().isNoContent());
        ack(customer.getId(), "SSE").andExpect(status().isNoContent()); // 다시 보내도 204
        ack(owner.getId(), "SSE").andExpect(status().isNotFound());    // 남의 알림
        ack(customer.getId(), "EMAIL").andExpect(status().isBadRequest());

        assertThat(job("PUSH")).containsEntry("status", "DONE").containsEntry("result", "ACKED");
        assertThat(alimtalkRow()).containsEntry("status", "SKIPPED").containsEntry("last_error_code", "ACKED");
        clock.set(finishedAt(notify).plusSeconds(60));
        worker.wake(NotificationJobKind.PUSH);
        alimtalkDispatcher.poll();
        verify(push, after(300).never()).send(any(), any(), any(), any());
        verify(alimtalk, never()).send(any());
        assertThat(jdbc.queryForObject("SELECT ack_channel FROM notification WHERE id = ?", String.class, notificationId()))
                .isEqualTo("SSE");
    }

    @Test
    void withoutAnAckThePushGoesThreeSecondsAfterTheSseEvent() {
        connect();
        call();
        var notify = awaitDone("NOTIFY");
        clock.set(finishedAt(notify).plusSeconds(2));
        worker.wake(NotificationJobKind.PUSH);
        verify(push, after(300).never()).send(any(), any(), any(), any());
        assertThat(job("PUSH")).containsEntry("status", "PENDING");

        clock.set(finishedAt(notify).plusSeconds(3));
        worker.wake(NotificationJobKind.PUSH);
        assertThat(awaitDone("PUSH").get("result")).isEqualTo("SENT");
    }

    @Test
    void anAckAfterThePushStopsOnlyTheAlimtalk() throws Exception {
        call();
        awaitDone("NOTIFY");
        worker.wake(NotificationJobKind.PUSH);
        var sent = awaitDone("PUSH");

        ack(customer.getId(), "PUSH").andExpect(status().isNoContent()); // 서비스 워커가 띄운 뒤 확인
        clock.set(finishedAt(sent).plusSeconds(31));
        alimtalkDispatcher.poll();
        verify(alimtalk, never()).send(any());
        assertThat(alimtalkRow()).containsEntry("status", "SKIPPED");
    }

    @Test
    void anAckWhileThePushIsBeingClaimedStopsItBeforeSending() throws Exception {
        blockNotifyLane(); // 푸시가 생성 + 3초 전에 나가지 않게 SSE 단계를 붙잡아 둔다
        call();
        // 푸시 작업을 이미 가져간 상태(PROCESSING)에서 확인이 온다: 취소 UPDATE는 PENDING만 건드린다
        jdbc.update("""
                UPDATE notification_job SET status = 'PROCESSING', attempt_count = 1, started_at = now(),
                    lease_until = now() + interval '30 seconds'
                WHERE kind = 'PUSH' AND member_id = ?""", customer.getId());
        ack(customer.getId(), "SSE").andExpect(status().isNoContent());
        assertThat(job("PUSH")).containsEntry("status", "PROCESSING");

        var claimed = jobs.findById(((Number) job("PUSH").get("id")).longValue()).orElseThrow();
        assertThat(pushSender.send(claimed, () -> {})).isEqualTo(NotificationJobResult.ACKED);
        verify(push, never()).send(any(), any(), any(), any());
        assertThat(alimtalkRow()).containsEntry("status", "SKIPPED");
    }

    // W1 번호 발급 알림(묶음 경로)도 같은 단계: 보류로 저장 → SSE 결과 뒤 웹 푸시, 알림톡 없음
    @Test
    void batchedRegisteredNotificationsFollowTheSameStages() {
        var event = com.catchtable.waiting.dto.WaitingRegisteredPayload.event(customer.getId(), java.util.UUID.randomUUID(),
                waiting.getId(), 1, store.getId(), store.getName(), LocalDate.now(clock));
        tx.executeWithoutResult(s -> events.publishEvent(
                new com.catchtable.notification.dto.CustomerNotificationBatch(List.of(event))));
        assertThat(notBefore("PUSH")).isIn(NotificationStages.HELD.toInstant(),
                finishedAtOrNull("NOTIFY")); // NOTIFY가 이미 끝났으면 그 시각으로 풀려 있다
        var notify = awaitDone("NOTIFY");
        assertThat(notBefore("PUSH")).isEqualTo(finishedAt(notify).toInstant());
        worker.wake(NotificationJobKind.PUSH);
        assertThat(awaitDone("PUSH").get("result")).isEqualTo("SENT");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM alimtalk_outbox WHERE waiting_id = ?", Long.class,
                waiting.getId())).isZero();
    }

    private java.time.Instant finishedAtOrNull(String kind) {
        var job = job(kind);
        return job.get("finished_at") == null ? NotificationStages.HELD.toInstant() : finishedAt(job).toInstant();
    }

    // 검토 M4: 호출의 웹 푸시는 SSE(NOTIFY 레인)가 밀려 있어도 생성 + 3초에 간다
    @Test
    void aCallPushGoesThreeSecondsAfterCreationEvenIfTheSseIsStuck() {
        blockNotifyLane();
        call();
        assertThat(notBefore("PUSH")).isEqualTo(START.plusSeconds(3).toInstant());
        clock.set(START.plusSeconds(3));
        worker.wake(NotificationJobKind.PUSH);
        assertThat(awaitDone("PUSH").get("result")).isEqualTo("SENT");
        assertThat(job("NOTIFY", "WAITING_CALLED")).containsEntry("status", "PENDING");
    }

    // 검토 F1: 호출 상한으로 푸시가 먼저 끝났는데 보내지 못했으면(구독 없음), SSE 결과 + 3초까지 알림톡을 미룬다
    @Test
    void aCallWithoutSubscriptionStillWaitsForTheSseAckBeforeTheAlimtalk() throws Exception {
        jdbc.update("DELETE FROM push_subscription WHERE member_id = ?", customer.getId());
        connect();
        blockNotifyLane();
        call();
        clock.set(START.plusSeconds(3));
        worker.wake(NotificationJobKind.PUSH);
        assertThat(awaitDone("PUSH").get("result")).isEqualTo("NO_SUBSCRIPTION");
        assertThat(alimtalkDue()).isEqualTo(NotificationStages.HELD.toInstant()); // SSE가 아직이라 보류 유지

        clock.set(START.plusSeconds(4));
        alimtalkDispatcher.poll();
        verify(alimtalk, never()).send(any());
        assertThat(alimtalkRow()).containsEntry("status", "PENDING");

        // SSE가 4초에 전달되면 알림톡은 7초. 그 전에 확인하면 나가지 않는다
        jdbc.update("DELETE FROM notification_job WHERE job_key = ?", "blocker:" + customer.getId());
        worker.wake(NotificationJobKind.NOTIFY);
        await().atMost(Duration.ofSeconds(5)).until(() -> "DONE".equals(job("NOTIFY", "WAITING_CALLED").get("status")));
        assertThat(job("NOTIFY", "WAITING_CALLED")).containsEntry("result", "SENT");
        assertThat(alimtalkDue()).isEqualTo(START.plusSeconds(7).toInstant());
        clock.set(START.plusSeconds(5));
        ack(customer.getId(), "SSE").andExpect(status().isNoContent());
        clock.set(START.plusSeconds(8));
        alimtalkDispatcher.poll();
        verify(alimtalk, never()).send(any());
        assertThat(alimtalkRow()).containsEntry("status", "SKIPPED");
    }

    // 연결도 구독도 없는 손님은 지금처럼 바로 알림톡
    @Test
    void aCallWithoutConnectionOrSubscriptionGoesToAlimtalkAtOnce() {
        jdbc.update("DELETE FROM push_subscription WHERE member_id = ?", customer.getId());
        call();
        assertThat(awaitDone("NOTIFY").get("result")).isEqualTo("NO_CONNECTION");
        var pushed = awaitDone("PUSH");
        assertThat(pushed.get("result")).isEqualTo("NO_SUBSCRIPTION");
        assertThat(alimtalkDue()).isEqualTo(finishedAt(pushed).toInstant());
        alimtalkDispatcher.poll();
        verify(alimtalk).send(any());
    }

    // 검토 M3: 끈 앱은 기동할 때, 그리고 결과를 기록할 때 켠 앱이 남긴 보류 단계를 풀어 기존 동시 발송처럼 만든다
    @Test
    void aSwitchedOffAppReleasesHeldStages() {
        blockNotifyLane();
        call();
        assertThat(alimtalkDue()).isEqualTo(NotificationStages.HELD.toInstant());
        var off = new NotificationStages(false, false, jdbc, mapper, clock, meters, null);

        off.releaseHeldWhenDisabled();

        assertThat(jdbc.queryForObject("SELECT not_before FROM notification_job WHERE kind = 'PUSH' AND member_id = ?",
                OffsetDateTime.class, customer.getId())).isNull();
        assertThat(alimtalkDue()).isEqualTo(START.toInstant());
    }

    @Test
    void aSwitchedOffAppReleasesTheHeldPushWhenItRecordsTheSseResult() {
        var registered = com.catchtable.waiting.dto.WaitingRegisteredPayload.event(customer.getId(),
                java.util.UUID.randomUUID(), waiting.getId(), 1, store.getId(), store.getName(), LocalDate.now(clock));
        blockNotifyLane();
        tx.executeWithoutResult(s -> events.publishEvent(
                new com.catchtable.notification.dto.CustomerNotificationBatch(List.of(registered))));
        assertThat(notBefore("PUSH")).isEqualTo(NotificationStages.HELD.toInstant());
        var notify = jobs.findById(((Number) job("NOTIFY", "WAITING_REGISTERED").get("id")).longValue()).orElseThrow();
        notify.claim(OffsetDateTime.now(clock), Duration.ofSeconds(30));
        notify.complete(NotificationJobResult.NO_CONNECTION, OffsetDateTime.now(clock));
        var off = new NotificationStages(false, false, jdbc, mapper, clock, meters, null);

        tx.executeWithoutResult(s -> off.finished(notify));

        assertThat(jdbc.queryForObject("SELECT not_before FROM notification_job WHERE kind = 'PUSH' AND member_id = ?",
                OffsetDateTime.class, customer.getId())).isNull();
    }

    // 같은 회원의 앞선 NOTIFY가 처리 중이면 뒤 NOTIFY는 가져가지 않는다 (회원별 순서 조건)
    private void blockNotifyLane() {
        jdbc.update("""
                INSERT INTO notification_job (kind, job_key, member_id, event_type, target_id, payload, status,
                    attempt_count, created_at, started_at, lease_until)
                VALUES ('NOTIFY', ?, ?, 'RESERVATION_CANCELED', 1, '{}', 'PROCESSING', 1, ?, ?, ?)""",
                "blocker:" + customer.getId(), customer.getId(), START, START, START.plusHours(1));
    }

    private Map<String, Object> job(String kind, String type) {
        return jdbc.queryForMap("SELECT * FROM notification_job WHERE kind = ? AND member_id = ? AND event_type = ?",
                kind, customer.getId(), type);
    }

    @Test
    void stagedDeliveryRequiresReplay() {
        assertThatThrownBy(() -> new NotificationStages(true, false, jdbc, mapper, clock, meters, null))
                .isInstanceOf(IllegalStateException.class);
    }

    private void call() {
        waitingService.callWaiting(owner.getId(), waiting.getId());
    }

    private void connect() {
        tab = mock(SseEmitter.class);
        connections.save(customer.getId(), tab);
    }

    private org.springframework.test.web.servlet.ResultActions ack(Long memberId, String channel) throws Exception {
        return mvc.perform(post("/api/user/notifications/{id}/ack", notificationId())
                .header("X-Member-Id", memberId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"channel\":\"" + channel + "\"}"));
    }

    private Long notificationId() {
        return jdbc.queryForObject("SELECT id FROM notification WHERE member_id = ? AND type = 'WAITING_CALLED'",
                Long.class, customer.getId());
    }

    private Map<String, Object> job(String kind) {
        return jdbc.queryForMap("SELECT * FROM notification_job WHERE kind = ? AND member_id = ?", kind, customer.getId());
    }

    private Map<String, Object> awaitDone(String kind) {
        await().atMost(Duration.ofSeconds(5)).until(() -> "DONE".equals(job(kind).get("status")));
        return job(kind);
    }

    private java.time.Instant notBefore(String kind) {
        return jdbc.queryForObject("SELECT not_before FROM notification_job WHERE kind = ? AND member_id = ?",
                OffsetDateTime.class, kind, customer.getId()).toInstant();
    }

    private static OffsetDateTime finishedAt(Map<String, Object> job) {
        return ((java.sql.Timestamp) job.get("finished_at")).toInstant().atOffset(START.getOffset());
    }

    private Map<String, Object> alimtalkRow() {
        return jdbc.queryForMap("SELECT * FROM alimtalk_outbox WHERE waiting_id = ?", waiting.getId());
    }

    private java.time.Instant alimtalkDue() {
        return jdbc.queryForObject("SELECT next_attempt_at FROM alimtalk_outbox WHERE waiting_id = ?",
                OffsetDateTime.class, waiting.getId()).toInstant();
    }

    private double escalations(String to) {
        var counter = meters.find("notification.staged.escalations").tag("to", to).counter();
        return counter == null ? 0 : counter.count();
    }
}
