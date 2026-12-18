package com.catchtable.notification.repository;

import com.catchtable.notification.entity.NotificationJob;
import com.catchtable.notification.entity.NotificationJobKind;
import com.catchtable.notification.entity.NotificationJobStatus;
import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface NotificationJobRepository extends JpaRepository<NotificationJob, Long> {

    // ── 저장 (업무 TX 안에서 호출) ─────────────────────────────

    // 고객 알림 1건. 같은 job_key면 건너뜀 (저장 1, 건너뜀 0)
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job
                (kind, job_key, member_id, event_type, target_id, call_count, payload, status, created_at)
            values ('NOTIFY', :jobKey, :memberId, :eventType, :targetId, :callCount,
                    cast(:payload as jsonb), 'PENDING', :now)
            on conflict (job_key) do nothing
            """, nativeQuery = true)
    int insertNotifyIfAbsent(@Param("jobKey") String jobKey,
                             @Param("memberId") Long memberId,
                             @Param("eventType") String eventType,
                             @Param("targetId") Long targetId,
                             @Param("callCount") Integer callCount,
                             @Param("payload") String payload,
                             @Param("now") OffsetDateTime now);

    // 웹 푸시 1건. job_key = NOTIFY 키 + ":PUSH", 같은 키면 건너뜀 (저장 1, 건너뜀 0)
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job
                (kind, job_key, member_id, event_type, target_id, call_count, payload, status, created_at)
            values ('PUSH', :jobKey, :memberId, :eventType, :targetId, :callCount,
                    cast(:payload as jsonb), 'PENDING', :now)
            on conflict (job_key) do nothing
            """, nativeQuery = true)
    int insertPushIfAbsent(@Param("jobKey") String jobKey,
                           @Param("memberId") Long memberId,
                           @Param("eventType") String eventType,
                           @Param("targetId") Long targetId,
                           @Param("callCount") Integer callCount,
                           @Param("payload") String payload,
                           @Param("now") OffsetDateTime now);

    // 단계적 전달(N3): 웹 푸시를 앞 단계가 끝날 때까지 보류(not_before = 먼 미래)로 저장
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job
                (kind, job_key, member_id, event_type, target_id, call_count, payload, status, created_at, not_before)
            values ('PUSH', :jobKey, :memberId, :eventType, :targetId, :callCount,
                    cast(:payload as jsonb), 'PENDING', :now, :notBefore)
            on conflict (job_key) do nothing
            """, nativeQuery = true)
    int insertHeldPushIfAbsent(@Param("jobKey") String jobKey,
                               @Param("memberId") Long memberId,
                               @Param("eventType") String eventType,
                               @Param("targetId") Long targetId,
                               @Param("callCount") Integer callCount,
                               @Param("payload") String payload,
                               @Param("now") OffsetDateTime now,
                               @Param("notBefore") OffsetDateTime notBefore);

    // 기존 PENDING도 업무 커밋까지 잠가 워커가 변경 전 목록을 읽지 않게 한다.
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job (kind, store_id, status, created_at)
            values ('REFRESH', :storeId, 'PENDING', :now)
            on conflict (store_id) where kind = 'REFRESH' and status = 'PENDING'
            do update set created_at = notification_job.created_at
            """, nativeQuery = true)
    int coalesceRefresh(@Param("storeId") Long storeId,
                              @Param("now") OffsetDateTime now);

    // 같은 매장·날짜의 최초 작업 시각을 유지하면서 마지막 변경의 커밋을 기다린다.
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job (kind, store_id, waiting_date, status, created_at)
            values ('QUEUE', :storeId, :waitingDate, 'PENDING', :now)
            on conflict (store_id, waiting_date) where kind = 'QUEUE' and status = 'PENDING'
            do update set created_at = notification_job.created_at
            """, nativeQuery = true)
    int coalesceQueue(@Param("storeId") Long storeId,
                            @Param("waitingDate") LocalDate waitingDate,
                            @Param("now") OffsetDateTime now);

    // 연결이 다른 앱에 있는 점주 갱신을 그 앱 몫으로 만든다. created_at은 원래 작업 시각 (지연 측정 기준)
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job (kind, store_id, instance_id, status, created_at)
            values ('REFRESH_APP', :storeId, :instanceId, 'PENDING', :createdAt)
            on conflict (store_id, instance_id) where kind = 'REFRESH_APP' and status = 'PENDING'
            do nothing
            """, nativeQuery = true)
    int insertRefreshForInstance(@Param("storeId") Long storeId,
                                 @Param("instanceId") String instanceId,
                                 @Param("createdAt") OffsetDateTime createdAt);

    // 연결이 다른 앱에 있는 손님 순번을 그 앱 몫으로 만든다. 순번은 그 앱이 보낼 때 다시 조회한다
    @Transactional
    @Modifying
    @Query(value = """
            insert into notification_job (kind, store_id, waiting_date, instance_id, status, created_at)
            values ('QUEUE_APP', :storeId, :waitingDate, :instanceId, 'PENDING', :createdAt)
            on conflict (store_id, waiting_date, instance_id) where kind = 'QUEUE_APP' and status = 'PENDING'
            do nothing
            """, nativeQuery = true)
    int insertQueueForInstance(@Param("storeId") Long storeId,
                               @Param("waitingDate") LocalDate waitingDate,
                               @Param("instanceId") String instanceId,
                               @Param("createdAt") OffsetDateTime createdAt);

    // ── 가져가기 (전송 스레드, 짧은 TX 안에서 호출) ─────────────

    // ── 가져가기 SQL 조각 ──
    // 상태 조건을 PENDING / lease가 지난 PROCESSING으로 나눠 따로 묻는다. 둘을 OR로 묶으면 부분 인덱스
    // (idx_notification_job_pending, idx_notification_job_lease)를 못 쓰고 끝난 작업(최대 7일)까지 id 순서로 훑는다.
    // 그래서 이력이 쌓일수록 가져가기 한 번이 느려졌다 (측정: NOTIFY 레인 처리량 붕괴)
    String CLAIM_PENDING = "select j.* from notification_job j where j.kind in (:kinds) and j.status = 'PENDING'";
    String CLAIM_EXPIRED = "select j.* from notification_job j where j.kind in (:kinds)"
            + " and j.status = 'PROCESSING' and j.lease_until <= :now";
    // 같은 회원 NOTIFY, 같은 매장(·날짜·앱) REFRESH·QUEUE는 앞선 작업이 끝날 때까지 가져가지 않는다
    String CLAIM_ORDER = """
              and (j.not_before is null or j.not_before <= :now)
              and (j.kind <> 'NOTIFY' or not exists (
                  select 1 from notification_job p where p.kind = 'NOTIFY' and p.member_id = j.member_id
                    and p.status in ('PENDING', 'PROCESSING') and p.id < j.id))
              and (j.kind = 'NOTIFY' or not exists (
                  select 1 from notification_job p where p.kind in ('QUEUE', 'REFRESH', 'QUEUE_APP', 'REFRESH_APP') and p.kind = j.kind
                    and p.store_id = j.store_id and p.waiting_date is not distinct from j.waiting_date
                    and p.instance_id is not distinct from j.instance_id
                    and p.status in ('PENDING', 'PROCESSING') and p.id < j.id))
            """;
    // 앱 간 전달(notification.cluster.enabled): 수신자 위치 조건.
    // NOTIFY: 수신자 연결이 이 앱에 있거나 살아 있는 앱 어디에도 없을 때만. 다른 앱에만 있으면 그 앱이 가져간다.
    // REFRESH·QUEUE는 어느 앱이나, 앱 몫(REFRESH_APP·QUEUE_APP)은 그 앱만(그 앱이 죽었으면 아무 앱이나). PUSH는 조건 없음.
    // 생존 판단은 DB 시각 기준 (앱마다 시계가 달라도 같은 판단)
    String CLAIM_ROUTE = """
              and (j.kind = 'PUSH'
                or (j.kind = 'NOTIFY' and (
                    exists (select 1 from notification_connection c where c.member_id = j.member_id
                              and c.instance_id = :instanceId and c.seen_at > now() - interval '15 seconds')
                    or not exists (select 1 from notification_connection c where c.member_id = j.member_id
                              and c.seen_at > now() - interval '15 seconds')))
                or j.kind in ('REFRESH', 'QUEUE')
                or (j.kind in ('REFRESH_APP', 'QUEUE_APP') and (
                    j.instance_id = :instanceId
                    or not exists (select 1 from notification_connection c where c.instance_id = j.instance_id
                              and c.seen_at > now() - interval '15 seconds'))))
            """;
    String CLAIM_TAIL = " order by j.id limit :limit for update of j skip locked";

    // 가져갈 수 있는 작업을 잠그고 읽음. 다른 TX가 잠근 행은 건너뜀
    @Query(value = CLAIM_PENDING + CLAIM_ORDER + CLAIM_TAIL, nativeQuery = true)
    List<NotificationJob> lockPending(@Param("kinds") Collection<String> kinds,
                                      @Param("now") OffsetDateTime now,
                                      @Param("limit") int limit);

    @Query(value = CLAIM_EXPIRED + CLAIM_ORDER + CLAIM_TAIL, nativeQuery = true)
    List<NotificationJob> lockExpired(@Param("kinds") Collection<String> kinds,
                                      @Param("now") OffsetDateTime now,
                                      @Param("limit") int limit);

    @Query(value = CLAIM_PENDING + CLAIM_ORDER + CLAIM_ROUTE + CLAIM_TAIL, nativeQuery = true)
    List<NotificationJob> lockPendingRouted(@Param("kinds") Collection<String> kinds,
                                            @Param("now") OffsetDateTime now,
                                            @Param("limit") int limit,
                                            @Param("instanceId") String instanceId);

    @Query(value = CLAIM_EXPIRED + CLAIM_ORDER + CLAIM_ROUTE + CLAIM_TAIL, nativeQuery = true)
    List<NotificationJob> lockExpiredRouted(@Param("kinds") Collection<String> kinds,
                                            @Param("now") OffsetDateTime now,
                                            @Param("limit") int limit,
                                            @Param("instanceId") String instanceId);

    // 가져간 작업을 보내지 않고 PENDING으로 되돌린다 (앱 간 전달: 수신자 연결이 다른 앱에 있음)
    @Modifying
    @Query(value = "update notification_job set status = 'PENDING', lease_until = null"
            + " where id = :id and attempt_count = :attempt and status = 'PROCESSING'", nativeQuery = true)
    int releaseClaim(@Param("id") long id, @Param("attempt") int attempt);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    Optional<NotificationJob> findByIdAndAttemptCountAndStatus(
            Long id, int attemptCount, NotificationJobStatus status);

    @Modifying
    @Query("""
            update NotificationJob j set j.leaseUntil = :until
            where j.id = :id and j.attemptCount = :attempt and j.leaseUntil > :now
              and j.status = com.catchtable.notification.entity.NotificationJobStatus.PROCESSING
            """)
    int renewCurrentAttempt(@Param("id") long id, @Param("attempt") int attempt,
                            @Param("now") OffsetDateTime now, @Param("until") OffsetDateTime until);

    // 멈춘 REFRESH를 다시 가져갔을 때, 같은 매장에 새 PENDING이 있는지
    // 앱별 작업은 같은 앱 몫끼리만 비교한다 (instanceId null이면 원래 작업끼리)
    boolean existsByKindAndStoreIdAndInstanceIdAndStatus(NotificationJobKind kind, Long storeId, String instanceId,
                                                         NotificationJobStatus status);

    // 멈춘 QUEUE를 다시 가져갔을 때, 같은 매장·날짜에 새 PENDING이 있는지
    boolean existsByKindAndStoreIdAndWaitingDateAndInstanceIdAndStatus(NotificationJobKind kind, Long storeId,
                                                                       LocalDate waitingDate, String instanceId,
                                                                       NotificationJobStatus status);

    // ── 정리 ───────────────────────────────────────────────

    // 끝난 지 오래된 작업 삭제 (영구 기록은 알림함이 맡음)
    @Transactional
    @Modifying
    @Query("""
            delete from NotificationJob j
            where j.status in (com.catchtable.notification.entity.NotificationJobStatus.DONE,
                               com.catchtable.notification.entity.NotificationJobStatus.FAILED)
              and j.finishedAt < :threshold
            """)
    int deleteFinishedBefore(@Param("threshold") OffsetDateTime threshold);
}
