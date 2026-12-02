package com.catchtable.notification.repository;

import com.catchtable.notification.entity.PushSubscription;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.util.List;

public interface PushSubscriptionRepository extends JpaRepository<PushSubscription, Long> {

    // 같은 브라우저는 한 행. 다른 회원이 다시 구독하면 회원과 키를 바꾼다
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query(value = """
            insert into push_subscription (member_id, endpoint, p256dh, auth, created_at, updated_at)
            values (:memberId, :endpoint, :p256dh, :auth, :now, :now)
            on conflict (endpoint) do update
                set member_id = excluded.member_id,
                    p256dh = excluded.p256dh,
                    auth = excluded.auth,
                    updated_at = excluded.updated_at
            """, nativeQuery = true)
    int upsert(@Param("memberId") Long memberId,
               @Param("endpoint") String endpoint,
               @Param("p256dh") String p256dh,
               @Param("auth") String auth,
               @Param("now") OffsetDateTime now);

    List<PushSubscription> findAllByMemberId(Long memberId);

    // 본인 구독만 삭제 (로그아웃·구독 해제)
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("delete from PushSubscription s where s.memberId = :memberId and s.endpoint = :endpoint")
    int deleteByMemberIdAndEndpoint(@Param("memberId") Long memberId, @Param("endpoint") String endpoint);

    // 푸시 서비스가 404·410으로 답한 구독 삭제 (전송 스레드, TX 밖에서 호출)
    @Transactional
    @Modifying(clearAutomatically = true)
    @Query("delete from PushSubscription s where s.endpoint = :endpoint")
    int deleteByEndpoint(@Param("endpoint") String endpoint);
}
