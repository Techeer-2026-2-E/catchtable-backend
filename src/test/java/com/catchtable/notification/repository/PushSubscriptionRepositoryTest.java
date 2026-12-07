package com.catchtable.notification.repository;

import com.catchtable.notification.entity.PushSubscription;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

// 각 테스트는 롤백된다
@SpringBootTest
@Transactional
class PushSubscriptionRepositoryTest {

    private static final String ENDPOINT = "https://fcm.googleapis.com/fcm/send/test-endpoint";
    private static final String OTHER_ENDPOINT = "https://updates.push.services.mozilla.com/wpush/v2/test";

    @Autowired PushSubscriptionRepository subscriptions;
    @Autowired NotificationJobRepository jobs;
    @Autowired JdbcTemplate jdbc;

    private final OffsetDateTime now = OffsetDateTime.now();
    private Long memberA;
    private Long memberB;

    @BeforeEach
    void setUp() {
        memberA = insertMember("고객A");
        memberB = insertMember("고객B");
    }

    @Test
    @DisplayName("같은 endpoint를 다른 회원이 저장하면 한 행이 새 회원으로 옮겨진다")
    void upsertSameEndpointMovesToNewMember() {
        subscriptions.upsert(memberA, ENDPOINT, "p1", "a1", now);
        subscriptions.upsert(memberB, ENDPOINT, "p2", "a2", now.plusSeconds(1));

        assertThat(subscriptions.findAllByMemberId(memberA)).isEmpty();
        assertThat(subscriptions.findAllByMemberId(memberB)).singleElement()
                .satisfies(s -> {
                    assertThat(s.getP256dh()).isEqualTo("p2");
                    assertThat(s.getAuth()).isEqualTo("a2");
                });
        assertThat(countSubscriptions(ENDPOINT)).isOne();
    }

    @Test
    @DisplayName("한 회원이 브라우저 두 곳에서 구독하면 두 행이다")
    void oneMemberManyBrowsers() {
        subscriptions.upsert(memberA, ENDPOINT, "p1", "a1", now);
        subscriptions.upsert(memberA, OTHER_ENDPOINT, "p2", "a2", now);

        assertThat(subscriptions.findAllByMemberId(memberA))
                .extracting(PushSubscription::getEndpoint)
                .containsExactlyInAnyOrder(ENDPOINT, OTHER_ENDPOINT);
    }

    @Test
    @DisplayName("구독 삭제는 회원과 endpoint가 모두 맞을 때만 지운다")
    void deleteRequiresOwner() {
        subscriptions.upsert(memberA, ENDPOINT, "p", "a", now);

        assertThat(subscriptions.deleteByMemberIdAndEndpoint(memberB, ENDPOINT)).isZero();
        assertThat(countSubscriptions(ENDPOINT)).isOne();
        assertThat(subscriptions.deleteByMemberIdAndEndpoint(memberA, ENDPOINT)).isOne();
        assertThat(countSubscriptions(ENDPOINT)).isZero();
    }

    @Test
    @DisplayName("endpoint로 삭제하면 그 구독만 지운다")
    void deleteByEndpoint() {
        subscriptions.upsert(memberA, ENDPOINT, "p1", "a1", now);
        subscriptions.upsert(memberA, OTHER_ENDPOINT, "p2", "a2", now);

        assertThat(subscriptions.deleteByEndpoint(ENDPOINT)).isOne();
        assertThat(subscriptions.findAllByMemberId(memberA)).singleElement()
                .extracting(PushSubscription::getEndpoint).isEqualTo(OTHER_ENDPOINT);
    }

    @Test
    @DisplayName("회원을 지우면 구독도 지워진다")
    void cascadeOnMemberDelete() {
        subscriptions.upsert(memberA, ENDPOINT, "p", "a", now);

        jdbc.update("DELETE FROM member WHERE id = ?", memberA);

        assertThat(countSubscriptions(ENDPOINT)).isZero();
    }

    @Test
    @DisplayName("NOTIFY 키와 ':PUSH' 키는 따로 저장되고, 같은 PUSH 키는 건너뛴다")
    void pushJobSkipsDuplicateKey() {
        assertThat(jobs.insertNotifyIfAbsent("k", memberA, "WAITING_EXPIRED", 1L, null, "{}", now)).isOne();
        assertThat(jobs.insertPushIfAbsent("k:PUSH", memberA, "WAITING_EXPIRED", 1L, null, "{}", now)).isOne();
        assertThat(jobs.insertPushIfAbsent("k:PUSH", memberA, "WAITING_EXPIRED", 1L, null, "{}", now)).isZero();

        assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM notification_job WHERE kind = 'PUSH' AND job_key = 'k:PUSH'",
                Integer.class)).isOne();
    }

    // CHECK 위반으로 트랜잭션이 중단되므로 예외 뒤에 다른 쿼리를 넣지 않는다
    @Test
    @DisplayName("푸시 대상이 아닌 알림 종류는 PUSH로 저장할 수 없다")
    void pushJobRejectsNonPushType() {
        assertThatThrownBy(() -> jobs.insertPushIfAbsent(
                "k:PUSH", memberA, "RESERVATION_CONFIRMED", 1L, null, "{}", now))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    private int countSubscriptions(String endpoint) {
        return jdbc.queryForObject(
                "SELECT count(*) FROM push_subscription WHERE endpoint = ?", Integer.class, endpoint);
    }

    private Long insertMember(String name) {
        return jdbc.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES (?, '010-0000-0000', 'CUSTOMER')
                RETURNING id""", Long.class, name);
    }
}
