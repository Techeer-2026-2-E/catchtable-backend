package com.catchtable.notification.job;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.repository.NotificationJobRepository;
import com.catchtable.notification.repository.SseEmitterRepository;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;

// 앱 간 알림 전달 (notification.cluster.enabled). 끄면 아무것도 하지 않고 앱 메모리 연결만 쓴다.
// - 연결 등록: 이 앱에 SSE 연결이 있는 수신자를 notification_connection에 남기고 5초마다 확인 시각을 갱신한다.
// - 깨우기 신호: 작업을 저장한 TX에서 pg_notify. 커밋될 때 모든 앱의 NotificationJobListener에 전달된다.
@Slf4j
@Component
public class NotificationCluster {

    static final String CHANNEL = "notification_job";
    static final long HEARTBEAT_MILLIS = 5_000;
    // 갱신 주기의 3배. 갱신 두 번을 연달아 놓쳐도(GC 멈춤, DB 순간 지연) 살아 있는 앱을 죽었다고 보지 않는다.
    // SQL의 interval '15 seconds'와 같은 값이다
    static final int EXPIRY_SECONDS = 15;
    private static final int DELETE_AFTER_SECONDS = 60;

    private final boolean enabled;
    private final String instanceId;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final SseEmitterRepository connections;
    private final NotificationJobRepository jobs;
    private volatile ScheduledExecutorService heartbeats;
    private final Set<Long> registering = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean registerQueued = new AtomicBoolean();

    @Autowired
    public NotificationCluster(@Value("${notification.cluster.enabled:false}") boolean enabled,
                               JdbcTemplate jdbc, TransactionTemplate tx, SseEmitterRepository connections,
                               NotificationJobRepository jobs) {
        this(enabled, newInstanceId(), jdbc, tx, connections, jobs);
    }

    // 테스트에서 앱 여러 대를 흉내 낼 때 인스턴스 id를 정한다
    NotificationCluster(boolean enabled, String instanceId, JdbcTemplate jdbc, TransactionTemplate tx,
                        SseEmitterRepository connections, NotificationJobRepository jobs) {
        this.enabled = enabled;
        this.instanceId = instanceId;
        this.jdbc = jdbc;
        this.tx = tx;
        this.connections = connections;
        this.jobs = jobs;
        if (enabled) log.info("알림 앱 간 전달 켜짐 instanceId={}", instanceId);
    }

    // 기동마다 새 값. 컨테이너에서는 HOSTNAME(컨테이너 id)을 앞에 붙여 로그에서 앱을 알아보게 한다
    private static String newInstanceId() {
        String host = System.getenv().getOrDefault("HOSTNAME", "app");
        if (host.length() > 40) host = host.substring(0, 40);
        return host + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public boolean enabled() {
        return enabled;
    }

    // 갱신은 전용 스레드에서 돈다. 기본 스케줄러(스레드 1개)는 알림톡 동기 HTTP 등과 같이 써서
    // 15초 넘게 밀리면 이 앱 회원이 "연결 없음"으로 보일 수 있다 (검토 M2)
    @PostConstruct
    public void start() {
        if (!enabled) return;
        heartbeats = Executors.newSingleThreadScheduledExecutor(
                Thread.ofPlatform().daemon().name("notification-heartbeat").factory());
        heartbeats.scheduleWithFixedDelay(this::heartbeat, 0, HEARTBEAT_MILLIS, TimeUnit.MILLISECONDS);
    }

    // 정상 종료: 이 앱의 연결 행을 지워 다른 앱이 15초 만료를 기다리지 않게 한다 (검토 L7)
    @PreDestroy
    public void shutdown() {
        if (heartbeats != null) {
            heartbeats.shutdownNow();
            try {
                // 진행 중인 갱신이 삭제 뒤에 행을 다시 넣지 않게 끝나기를 잠깐 기다린다 (검토 F3)
                heartbeats.awaitTermination(1, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (!enabled) return;
        try {
            jdbc.update("delete from notification_connection where instance_id = ?", instanceId);
        } catch (RuntimeException e) {
            log.warn("종료 중 알림 연결 행 정리 실패, 15초 뒤 만료됨: {}", e.toString());
        }
    }

    // 이 수신자의 로컬 연결이 하나도 없으면 이 앱의 행을 바로 지운다 (검토 M1). 지운 사이 새로 연결됐으면 다시 등록
    public void disconnected(Long memberId) {
        if (!enabled || !connections.connections(memberId).isEmpty()) return;
        try {
            forget(memberId);
        } catch (DataAccessException e) {
            log.warn("알림 연결 행 삭제 실패, 다음 갱신 때 정리 memberId={}: {}", memberId, e.toString());
            return;
        }
        if (!connections.connections(memberId).isEmpty()) register(memberId);
    }

    boolean heartbeatStopped() {
        return heartbeats == null || heartbeats.isTerminated();
    }

    // 로컬 연결이 있으면 등록한다
    void registerIfConnected(Long memberId) {
        if (enabled && !connections.connections(memberId).isEmpty()) register(memberId);
    }

    // 이 앱의 이 수신자 행을 지운다
    void forget(Long memberId) {
        if (!enabled) return;
        jdbc.update("delete from notification_connection where member_id = ? and instance_id = ?", memberId, instanceId);
    }

    // 주어진 회원 중 살아 있는 다른 앱에 연결 행이 있는 회원 (그 앱에 작업을 넘긴다). 가져가기 묶음당 한 번
    public Set<Long> connectedElsewhere(Collection<Long> memberIds) {
        if (!enabled || memberIds.isEmpty()) return Set.of();
        return Set.copyOf(jdbc.queryForList(
                "select distinct member_id from notification_connection where member_id = any(?::bigint[])"
                        + " and instance_id <> ? and seen_at > now() - make_interval(secs => ?)",
                Long.class, memberIds.toArray(Long[]::new), instanceId, EXPIRY_SECONDS));
    }

    public String instanceId() {
        return instanceId;
    }

    // SSE 구독이 준비된 직후. 그 콜백은 SSE 출력 모니터 안에서, 접수를 켜면 가상 요청 스레드에서 돈다.
    // JDK 21에서 모니터 안의 가상 스레드가 DB 연결을 기다리면 캐리어가 묶여, 연결을 쥔 다른 가상 스레드가
    // 돌지 못하고 풀이 멈춘다. 그래서 여기서는 표시만 하고 갱신 스레드가 모아 한 문장으로 등록한다
    public void registerSoon(Long memberId) {
        if (!enabled || heartbeats == null) return; // 갱신이 없으면 등록할 곳도 없다 (종료 중)
        registering.add(memberId);
        if (!registerQueued.compareAndSet(false, true)) return;
        try {
            heartbeats.execute(this::flushRegistrations);
        } catch (RejectedExecutionException stopping) {
            registerQueued.set(false);
        }
    }

    void flushRegistrations() {
        registerQueued.set(false); // 이 뒤에 표시된 수신자는 다음 실행이 가져간다
        List<Long> members = new ArrayList<>();
        for (var it = registering.iterator(); it.hasNext(); ) {
            Long member = it.next();
            it.remove();
            if (!connections.connections(member).isEmpty()) members.add(member); // 그 사이 끊긴 수신자는 건너뛴다
        }
        if (members.isEmpty()) return;
        try {
            upsert(members.toArray(Long[]::new));
        } catch (DataAccessException e) {
            log.warn("알림 연결 등록 실패, 다음 갱신 때 다시 등록 {}명: {}", members.size(), e.toString());
        }
    }

    // 실패해도 다음 갱신(5초 안)에 다시 등록된다
    public void register(Long memberId) {
        if (!enabled) return;
        try {
            jdbc.update("""
                    insert into notification_connection (member_id, instance_id, seen_at) values (?, ?, now())
                    on conflict (member_id, instance_id) do update set seen_at = excluded.seen_at
                    """, memberId, instanceId);
        } catch (DataAccessException e) {
            log.warn("알림 연결 등록 실패, 다음 갱신 때 다시 등록 memberId={}: {}", memberId, e.toString());
        }
    }

    // 지금 연결된 수신자로 이 앱의 등록을 맞춘다. 끊긴 수신자 행은 지우고, 오래전에 죽은 앱의 행도 정리한다.
    // 같은 TX의 now()로 갱신하고 그보다 오래된 이 앱의 행만 지운다. 연결 목록은 TX 시작 뒤에 읽어
    // 그 사이 새로 등록된 행(시각이 같거나 늦음)을 지우지 않는다.
    public void heartbeat() {
        if (!enabled) return;
        try {
            tx.executeWithoutResult(status -> {
                jdbc.queryForObject("select now()", Object.class); // 이 TX의 now()를 연결 목록을 읽기 전에 고정
                upsert(connections.memberIds().toArray(Long[]::new));
                jdbc.update("delete from notification_connection where instance_id = ? and seen_at < now()", instanceId);
                jdbc.update("delete from notification_connection where seen_at < now() - make_interval(secs => ?)",
                        DELETE_AFTER_SECONDS);
            });
        } catch (RuntimeException e) {
            // 예약 실행이 예외로 멈추지 않게 모두 잡는다
            log.warn("알림 연결 갱신 실패, 다음 주기에 다시 시도: {}", e.toString());
        }
    }

    private void upsert(Long[] members) {
        jdbc.update("""
                insert into notification_connection (member_id, instance_id, seen_at)
                select m, ?, now() from unnest(?::bigint[]) m
                on conflict (member_id, instance_id) do update set seen_at = excluded.seen_at
                """, instanceId, members);
    }

    // 작업을 저장한 TX 안에서 호출. 커밋될 때 전달되고 롤백되면 버려진다. 같은 TX의 같은 신호는 하나로 합쳐진다
    public void signal(NotificationJobKind kind) {
        if (!enabled) return;
        jdbc.queryForObject("select pg_notify(?, ?)", Object.class, CHANNEL, kind.name());
    }

    // REFRESH·QUEUE 원래 작업을 처리할 때: 수신자 연결이 있는 다른 앱마다 그 앱 몫의 작업을 만든다.
    // 이 앱 몫은 호출한 쪽이 바로 보낸다. 반환값은 작업을 만든 앱 수
    public int forward(NotificationJob job, Collection<Long> recipients) {
        boolean root = job.getKind() == NotificationJobKind.REFRESH || job.getKind() == NotificationJobKind.QUEUE;
        if (!enabled || !root || recipients.isEmpty()) return 0; // 앱 몫(REFRESH_APP·QUEUE_APP)은 다시 나누지 않는다
        Integer count = tx.execute(status -> {
            List<String> others = jdbc.queryForList("""
                    select distinct instance_id from notification_connection
                    where member_id = any(?::bigint[]) and instance_id <> ?
                      and seen_at > now() - make_interval(secs => ?)
                    """, String.class, recipients.toArray(Long[]::new), instanceId, EXPIRY_SECONDS);
            for (String other : others) {
                if (job.getKind() == NotificationJobKind.REFRESH) {
                    jobs.insertRefreshForInstance(job.getStoreId(), other, job.getCreatedAt());
                } else {
                    jobs.insertQueueForInstance(job.getStoreId(), job.getWaitingDate(), other, job.getCreatedAt());
                }
            }
            if (!others.isEmpty()) signal(job.getKind());
            return others.size();
        });
        return count == null ? 0 : count;
    }
}
