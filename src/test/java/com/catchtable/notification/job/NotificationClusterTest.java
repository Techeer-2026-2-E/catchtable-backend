package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobResult;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.notification.repository.SseEmitterRepository;
import com.catchtable.payment.PaymentTestData;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.jdbc.DataSourceProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.time.Clock;
import java.time.Duration;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

// 같은 DB를 쓰는 앱 두 대(A, B)를 인스턴스 id만 다르게 흉내 낸다 (notification.cluster.enabled)
@SpringBootTest
class NotificationClusterTest {
    private static final Set<NotificationJobKind> NOTIFY = Set.of(NotificationJobKind.NOTIFY);

    @Autowired JdbcTemplate jdbc;
    @Autowired TransactionTemplate tx;
    @Autowired NotificationJobRepository jobs;
    @Autowired NotificationJobMetrics metrics;
    @Autowired NotificationStages stages;
    @Autowired NotificationJobSender contextSender;
    @Autowired DataSourceProperties dataSource;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final SseEmitterRepository connectionsA = new SseEmitterRepository();
    private final SseEmitterRepository connectionsB = new SseEmitterRepository();
    private final List<Runnable> stops = new ArrayList<>();
    private NotificationCluster appA;
    private NotificationCluster appB;
    private Long owner;
    private Long store;
    private Long member;

    @BeforeEach
    void prepare() {
        appA = new NotificationCluster(true, "test-A-" + suffix, jdbc, tx, connectionsA, jobs);
        appB = new NotificationCluster(true, "test-B-" + suffix, jdbc, tx, connectionsB, jobs);
        var data = new PaymentTestData(jdbc);
        owner = data.member("OWNER");
        store = data.store(owner);
        member = data.member("CUSTOMER");
    }

    @AfterEach
    void cleanup() {
        stops.forEach(Runnable::run);
        jdbc.update("DELETE FROM notification_connection WHERE instance_id LIKE ?", "test-%-" + suffix);
        new PaymentTestData(jdbc).deleteStore(store, List.of(owner, member));
    }

    // 검토 M1(a): 이 앱의 마지막 로컬 연결이 끊기면 연결 행을 바로 지운다
    @Test
    void theRowGoesAwayWhenTheLastLocalConnectionCloses() {
        var emitter = new SseEmitter();
        connectionsA.save(member, emitter);
        appA.register(member);
        appA.disconnected(member);
        assertThat(registered(appA.instanceId())).isEqualTo(1); // 아직 연결이 남아 있다

        connectionsA.delete(member, emitter);
        appA.disconnected(member);
        assertThat(registered(appA.instanceId())).isZero();
    }

    // 검토 M1(b): 행은 두 앱에 있지만 연결은 A에만 있다. B가 먼저 가져가도 NO_CONNECTION으로 끝내지 않고 A에 넘긴다
    @Test
    void anAppWithoutTheConnectionHandsTheJobToTheAppThatHasIt() {
        appA.register(member);
        appB.register(member); // 옮기기 전의 행이 남아 있다
        connectionsA.save(member, new SseEmitter());
        long id = enqueueNotify();
        NotificationJob claimed = claim(processor(appB), NOTIFY).stream().filter(j -> j.getId() == id).findFirst().orElseThrow();

        var writer = new SseConnectionWriter(connectionsB, Duration.ofSeconds(1), 4);
        stops.add(writer::close);
        var senderB = new NotificationJobSender(connectionsB,
                mock(com.catchtable.notification.service.NotificationSettingService.class, invocation -> true),
                mock(NotificationJobTargetQuery.class), new com.fasterxml.jackson.databind.ObjectMapper(),
                Clock.systemDefaultZone(), writer, appB);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> senderB.sendNotify(claimed, () -> {}))
                .isInstanceOf(NotificationJobSender.HandOff.class);

        tx.executeWithoutResult(s -> processor(appB).handOff(claimed));
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(registered(appB.instanceId())).isZero();
        assertThat(claimIds(processor(appB), NOTIFY)).doesNotContain(id);
        assertThat(claimIds(processor(appA), NOTIFY)).contains(id);
    }

    // 검토 F4: 넘기는 사이 회원이 이 앱에 다시 연결했으면 커밋 뒤 행을 되살린다
    @Test
    void aHandOffKeepsTheRowOfAMemberWhoReconnectedMeanwhile() {
        appA.register(member);
        appB.register(member);
        long id = enqueueNotify();
        NotificationJob claimed = claim(processor(appB), NOTIFY).stream().filter(j -> j.getId() == id).findFirst().orElseThrow();
        connectionsB.save(member, new SseEmitter()); // 보내기를 포기한 뒤 다시 연결

        tx.executeWithoutResult(s -> processor(appB).handOff(claimed));

        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(registered(appB.instanceId())).isEqualTo(1);
    }

    // 검토 M2·L7: 갱신은 기본 스케줄러가 아닌 전용 스레드에서 돌고, 정상 종료하면 이 앱의 행을 지운다
    @Test
    void heartbeatsRunOnTheirOwnThreadAndShutdownRemovesTheRows() {
        var connections = new SseEmitterRepository();
        connections.save(member, new SseEmitter());
        var app = new NotificationCluster(true, "test-C-" + suffix, jdbc, tx, connections, jobs);
        app.start();
        stops.add(app::shutdown);
        await().atMost(Duration.ofSeconds(3)).until(() -> registered(app.instanceId()) == 1);

        app.shutdown();
        assertThat(app.heartbeatStopped()).isTrue(); // 검토 F3: 진행 중인 갱신이 끝난 뒤 지운다
        assertThat(registered(app.instanceId())).isZero();
    }

    @Test
    void switchedOffIgnoresConnectionsOnOtherApps() {
        appA.register(member);
        long id = enqueueNotify();
        var off = new NotificationCluster(false, "test-off-" + suffix, jdbc, tx, new SseEmitterRepository(), jobs);
        assertThat(claimIds(processor(off), NOTIFY)).contains(id);
        // 꺼져 있으면 등록도 하지 않는다
        off.register(member);
        assertThat(registered("test-off-" + suffix)).isZero();
    }

    @Test
    void aJobForAMemberConnectedToAnotherAppIsLeftForThatApp() {
        appA.register(member);
        long id = enqueueNotify(); // 어느 앱이 만들었든 같은 테이블

        assertThat(claimIds(processor(appB), NOTIFY)).doesNotContain(id);
        assertThat(status(id)).isEqualTo("PENDING");
        assertThat(claimIds(processor(appA), NOTIFY)).contains(id);
    }

    @Test
    void aMemberConnectedNowhereIsFinishedRightAwayAsNoConnection() {
        long id = enqueueNotify();
        var claimed = claim(processor(appB), NOTIFY).stream().filter(j -> j.getId() == id).findFirst().orElseThrow();
        // B에는 이 회원 연결이 없으므로 기다리지 않고 NO_CONNECTION
        assertThat(contextSender.sendNotify(claimed, () -> {})).isEqualTo(NotificationJobResult.NO_CONNECTION);
    }

    // 3앱 측정 반영: 다른 앱 연결 여부는 가져가기 TX에서 묶음당 한 번 확인한다.
    // 그 회원만 넘기고, 어디에도 연결이 없는 회원은 전송 때 DB를 보지 않고 NO_CONNECTION으로 끝낸다
    @Test
    void onlyMembersConnectedElsewhereAreHandedOffAndTheRestEndWithoutADbLookup() {
        Long nowhere = new PaymentTestData(jdbc).member("CUSTOMER");
        try {
            appA.register(member);
            appB.register(member); // 옮기기 전의 행이 남아 B도 가져갈 수 있다. 연결은 A에만 있다
            long elsewhereId = enqueueNotify(member);
            long nowhereId = enqueueNotify(nowhere);
            var claimed = claim(processor(appB), NOTIFY);
            var toA = claimed.stream().filter(j -> j.getId() == elsewhereId).findFirst().orElseThrow();
            var toNobody = claimed.stream().filter(j -> j.getId() == nowhereId).findFirst().orElseThrow();

            var cluster = mock(NotificationCluster.class);
            var writer = new SseConnectionWriter(connectionsB, Duration.ofSeconds(1), 4);
            stops.add(writer::close);
            var senderB = new NotificationJobSender(connectionsB,
                    mock(com.catchtable.notification.service.NotificationSettingService.class, invocation -> true),
                    mock(NotificationJobTargetQuery.class), new com.fasterxml.jackson.databind.ObjectMapper(),
                    Clock.systemDefaultZone(), writer, cluster);
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> senderB.sendNotify(toA, () -> {}))
                    .isInstanceOf(NotificationJobSender.HandOff.class);
            assertThat(senderB.sendNotify(toNobody, () -> {})).isEqualTo(NotificationJobResult.NO_CONNECTION);
            verifyNoInteractions(cluster);
        } finally {
            jdbc.update("DELETE FROM notification_job WHERE member_id = ?", nowhere);
            jdbc.update("DELETE FROM member WHERE id = ?", nowhere);
        }
    }

    @Test
    void registrationsOfADeadAppExpire() {
        appA.register(member);
        jdbc.update("UPDATE notification_connection SET seen_at = now() - interval '16 seconds' WHERE instance_id = ?",
                appA.instanceId());
        long id = enqueueNotify();
        assertThat(claimIds(processor(appB), NOTIFY)).contains(id);

        // 오래된 행은 살아 있는 앱의 갱신이 지운다
        jdbc.update("UPDATE notification_connection SET seen_at = now() - interval '2 minutes' WHERE instance_id = ?",
                appA.instanceId());
        appB.heartbeat();
        assertThat(registered(appA.instanceId())).isZero();
    }

    @Test
    void heartbeatKeepsOnlyCurrentConnections() {
        var emitter = new SseEmitter();
        connectionsA.save(member, emitter);
        appA.heartbeat();
        assertThat(registered(appA.instanceId())).isEqualTo(1);

        connectionsA.delete(member, emitter);
        appA.heartbeat();
        assertThat(registered(appA.instanceId())).isZero();
    }

    @Test
    void theSafetyNetDeliversWhenTheWakeSignalIsMissed() {
        appA.register(member);
        var senderA = sender(NotificationJobResult.SENT);
        var senderB = sender(NotificationJobResult.NO_CONNECTION);
        var workerA = worker(appA, senderA);
        var workerB = worker(appB, senderB);
        long id = enqueueNotify(); // 신호 없이 저장 (NOTIFY를 놓친 경우)

        workerB.safetyNet();
        verify(senderB, after(300).never()).sendNotify(argThat(j -> j.getId() == id), any());
        workerA.safetyNet();
        await().atMost(Duration.ofSeconds(5)).until(() -> "DONE".equals(status(id)));
        assertThat(jobs.findById(id).orElseThrow().getResult()).isEqualTo(NotificationJobResult.SENT);
    }

    @Test
    void fanoutIsForwardedToEveryOtherAppWithRecipients() {
        appB.register(member);
        var day = LocalDate.of(2030, 1, 3);
        var created = OffsetDateTime.parse("2030-01-03T00:00:00Z");
        jobs.coalesceQueue(store, day, created);
        NotificationJob root = claim(processor(appA), Set.of(NotificationJobKind.QUEUE)).stream()
                .filter(j -> store.equals(j.getStoreId())).findFirst().orElseThrow();

        assertThat(appA.forward(root, List.of(member, owner))).isEqualTo(1);
        assertThat(appA.forward(root, List.of(member))).isEqualTo(1); // 대기 중인 B 몫은 하나로 합쳐짐
        Long child = jdbc.queryForObject("""
                SELECT id FROM notification_job WHERE kind = 'QUEUE_APP' AND store_id = ? AND instance_id = ?""",
                Long.class, store, appB.instanceId());
        assertThat(jobs.findById(child).orElseThrow().getCreatedAt()).isEqualTo(created);

        assertThat(claimIds(processor(appA), Set.of(NotificationJobKind.QUEUE, NotificationJobKind.QUEUE_APP))).doesNotContain(child);
        assertThat(claimIds(processor(appB), Set.of(NotificationJobKind.QUEUE, NotificationJobKind.QUEUE_APP))).contains(child);
        // 앱별 작업은 다시 나누지 않는다
        assertThat(appB.forward(jobs.findById(child).orElseThrow(), List.of(member))).isZero();
    }

    @Test
    void aJobSavedOnAppBIsSentByAppAOnTheWakeSignal() {
        appA.register(member);
        var senderA = sender(NotificationJobResult.SENT);
        var listenerA = new NotificationJobListener(appA, worker(appA, senderA), dataSource);
        listenerA.start();
        stops.add(listenerA::stop);
        await().atMost(Duration.ofSeconds(5)).until(() -> jdbc.queryForObject(
                "SELECT count(*) FROM pg_stat_activity WHERE application_name = ? AND query LIKE 'LISTEN%'",
                Long.class, NotificationJobListener.applicationName(appA.instanceId())) == 1);

        // B의 업무 TX: 작업 저장 + 신호. 안전망은 돌지 않는다
        long id = tx.execute(s -> {
            long saved = enqueueNotify();
            appB.signal(NotificationJobKind.NOTIFY);
            return saved;
        });
        await().atMost(Duration.ofSeconds(3)).until(() -> "DONE".equals(status(id)));
        verify(senderA).sendNotify(argThat(j -> j.getId() == id), any());
        assertThat(jobs.findById(id).orElseThrow().getResult()).isEqualTo(NotificationJobResult.SENT);
    }

    @Test
    void theListenerWakesTheWorkerAndReconnects() {
        var worker = mock(NotificationJobWorker.class);
        var listener = new NotificationJobListener(appA, worker, dataSource);
        listener.start();
        stops.add(listener::stop);
        verify(worker, timeout(5000)).wake(NotificationJobKind.QUEUE); // 연결 직후 한 번 확인

        jdbc.queryForObject("SELECT pg_notify(?, ?)", Object.class, NotificationCluster.CHANNEL, "NOTIFY");
        verify(worker, timeout(5000).times(2)).wake(NotificationJobKind.NOTIFY);

        // 전용 연결이 끊겨도 다시 연결해 신호를 받는다
        assertThat(jdbc.queryForObject("""
                SELECT count(pg_terminate_backend(pid)) FROM pg_stat_activity WHERE application_name = ?""",
                Long.class, NotificationJobListener.applicationName(appA.instanceId()))).isEqualTo(1);
        verify(worker, timeout(5000).times(2)).wake(NotificationJobKind.QUEUE);
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
            jdbc.queryForObject("SELECT pg_notify(?, ?)", Object.class, NotificationCluster.CHANNEL, "REFRESH");
            verify(worker, atLeastOnce()).wake(NotificationJobKind.REFRESH);
        });
    }

    @Test
    void savedJobsSignalOtherAppsOnlyWhenSwitchedOn() {
        var worker = mock(NotificationJobWorker.class);
        var listener = new NotificationJobListener(appA, worker, dataSource);
        listener.start();
        stops.add(listener::stop);
        verify(worker, timeout(5000)).wake(NotificationJobKind.QUEUE);

        var off = new NotificationCluster(false, "test-off-" + suffix, jdbc, tx, new SseEmitterRepository(), jobs);
        tx.executeWithoutResult(s -> off.signal(NotificationJobKind.REFRESH));
        verify(worker, after(1500).never()).wake(NotificationJobKind.REFRESH);

        tx.executeWithoutResult(s -> appB.signal(NotificationJobKind.REFRESH));
        verify(worker, timeout(5000)).wake(eq(NotificationJobKind.REFRESH));
    }

    private long enqueueNotify() {
        return enqueueNotify(member);
    }

    private long enqueueNotify(Long recipient) {
        jobs.insertNotifyIfAbsent("cluster-" + suffix + ":" + recipient, recipient, "RESERVATION_CANCELED", 1L, null,
                "{\"eventId\":\"cluster-" + suffix + "\"}", OffsetDateTime.now());
        return jdbc.queryForObject("SELECT id FROM notification_job WHERE member_id = ? AND kind = 'NOTIFY'",
                Long.class, recipient);
    }

    // 실제 앱처럼 claim·결과 기록이 각각 TX 하나에서 돈다
    private NotificationJobProcessor processor(NotificationCluster cluster) {
        return new NotificationJobProcessor(jobs, Clock.systemDefaultZone(), metrics, cluster, stages) {
            @Override
            public ClaimBatch claim(Collection<NotificationJobKind> kinds, int limit, Duration lease, int maxAttempts) {
                return tx.execute(s -> super.claim(kinds, limit, lease, maxAttempts));
            }

            @Override
            public void complete(Long jobId, int attempt, NotificationJobResult result) {
                tx.executeWithoutResult(s -> super.complete(jobId, attempt, result));
            }

            @Override
            public void completeAll(List<Completion> completions) {
                tx.executeWithoutResult(s -> super.completeAll(completions));
            }

            @Override
            public void completeFanout(Long jobId, int attempt, int recipients, int sentCount) {
                tx.executeWithoutResult(s -> super.completeFanout(jobId, attempt, recipients, sentCount));
            }
        };
    }

    // 다른 테스트가 남긴 작업을 함께 가져가도 정상 결과로 끝나게 한다
    private static NotificationJobSender sender(NotificationJobResult notifyResult) {
        var sender = mock(NotificationJobSender.class);
        when(sender.sendNotify(any(), any())).thenReturn(notifyResult);
        when(sender.sendQueue(any(), any())).thenReturn(new NotificationJobSender.FanoutResult(0, 0));
        when(sender.sendRefresh(any(), any())).thenReturn(new NotificationJobSender.FanoutResult(0, 0));
        return sender;
    }

    private NotificationJobWorker worker(NotificationCluster cluster, NotificationJobSender sender) {
        var push = mock(PushJobSender.class);
        when(push.send(any(), any())).thenReturn(NotificationJobResult.NO_SUBSCRIPTION);
        var worker = new NotificationJobWorker(processor(cluster), sender, push,
                Clock.systemDefaultZone(), true);
        stops.add(worker::shutdown);
        return worker;
    }

    private List<NotificationJob> claim(NotificationJobProcessor processor, Set<NotificationJobKind> kinds) {
        return processor.claim(kinds, 100, NotificationJobWorker.LEASE, NotificationJobWorker.MAX_ATTEMPTS).jobs();
    }

    private List<Long> claimIds(NotificationJobProcessor processor, Set<NotificationJobKind> kinds) {
        return claim(processor, kinds).stream().map(NotificationJob::getId).toList();
    }

    private String status(long id) {
        return jdbc.queryForObject("SELECT status FROM notification_job WHERE id = ?", String.class, id);
    }

    private long registered(String instanceId) {
        return jdbc.queryForObject("SELECT count(*) FROM notification_connection WHERE instance_id = ? AND member_id = ?",
                Long.class, instanceId, member);
    }
}
