package com.catchtable.waiting.repository;

import com.catchtable.waiting.entity.Waiting;
import com.catchtable.waiting.entity.WaitingStatus;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WaitingRepository extends JpaRepository<Waiting, Long> {

    // 매장 행을 함께 잠그지 않아 신청의 매장 락과 교착되지 않게 한다.
    @Query(value = """
            select w.* from waiting w
            join store s on s.id = w.store_id
            where w.id = :waitingId and s.owner_id = :ownerId
            for update of w
            """, nativeQuery = true)
    Optional<Waiting> findByIdAndOwnerIdForUpdate(@Param("waitingId") Long waitingId,
                                                @Param("ownerId") Long ownerId);

    // 본인 웨이팅 행 잠금
    @Query(value = """
            select * from waiting
            where id = :waitingId and member_id = :memberId
            for update
            """, nativeQuery = true)
    Optional<Waiting> findByIdAndMemberIdForUpdate(@Param("waitingId") Long waitingId,
                                                 @Param("memberId") Long memberId);

    // 호출 기한 지난 웨이팅
    @Query(value = """
            select id from waiting
            where status in ('CALLED', 'CONFIRMED') and call_expires_at < :now
            order by id
            """, nativeQuery = true)
    List<Long> findCallExpiredIds(@Param("now") OffsetDateTime now);

    // 호출 없이 접수일이 지난 대기
    @Query(value = """
            select id from waiting
            where status = 'WAITING' and waiting_date < :today
            order by id
            """, nativeQuery = true)
    List<Long> findUnattendedIds(@Param("today") LocalDate today);

    // 웨이팅 행만 잠금 (매장 락 없음)
    @Query(value = "select * from waiting where id = :waitingId for update", nativeQuery = true)
    Optional<Waiting> findByIdForUpdate(@Param("waitingId") Long waitingId);

    @EntityGraph(attributePaths = {"member"})
    List<Waiting> findAllByStoreIdAndWaitingDateAndStatusInOrderByQueueOrderAsc(
            Long storeId, LocalDate waitingDate, Collection<WaitingStatus> statuses);

    // 고객의 진행 중 웨이팅 조회 (같은 매장·같은 날)
    Optional<Waiting> findFirstByMemberIdAndStoreIdAndWaitingDateAndStatusIn(
            Long memberId, Long storeId, LocalDate waitingDate, Collection<WaitingStatus> statuses);

    List<Waiting> findByStoreIdAndWaitingDateAndMemberIdInAndStatusIn(
            Long storeId, LocalDate day, Collection<Long> members, Collection<WaitingStatus> statuses);

    // 해당 날짜에 진행 중인 웨이팅이 있는지 (영업시간 변경 충돌 검사용)
    boolean existsByStoreIdAndWaitingDateAndStatusIn(
            Long storeId, LocalDate waitingDate, Collection<WaitingStatus> statuses);

    // 오늘 마지막 대기번호 (없으면 0)
    @Query("""
            select coalesce(max(w.waitNumber), 0)
            from Waiting w
            where w.store.id = :storeId and w.waitingDate = :waitingDate
            """)
    int findMaxWaitNumber(@Param("storeId") Long storeId, @Param("waitingDate") LocalDate waitingDate);

    // 매장 id (잠금 없음, 매장 락 선행용)
    @Query("select w.store.id from Waiting w where w.id = :waitingId and w.store.owner.id = :ownerId")
    Optional<Long> findStoreIdByIdAndOwnerId(@Param("waitingId") Long waitingId, @Param("ownerId") Long ownerId);

    // 뒤 대기 중 팀 행 잠금 (정렬 순서는 매장 락 안에서만 변경)
    // LIMIT 없음: 잠금 대기 중 호출된 행이 빠져도 다음 대기 팀 선택
    @Query(value = """
            select * from waiting
            where store_id = :storeId and waiting_date = :waitingDate
              and status = 'WAITING' and queue_order > :queueOrder
            order by queue_order
            for update
            """, nativeQuery = true)
    List<Waiting> findActiveBehindForUpdate(@Param("storeId") Long storeId,
                                            @Param("waitingDate") LocalDate waitingDate,
                                            @Param("queueOrder") int queueOrder);

    // 내 앞 대기 팀 수 (정렬 순서 기준)
    long countByStoreIdAndWaitingDateAndStatusInAndQueueOrderLessThan(
            Long storeId, LocalDate waitingDate, Collection<WaitingStatus> statuses, int queueOrder);

    // 고객 내역 조회용 (매장명 표시를 위해 매장 함께 조회)
    @EntityGraph(attributePaths = {"store"})
    List<Waiting> findAllByMemberIdAndStatusIn(Long memberId, Collection<WaitingStatus> statuses);

    @EntityGraph(attributePaths = {"store"})
    Optional<Waiting> findByIdAndMemberId(Long id, Long memberId);
}
