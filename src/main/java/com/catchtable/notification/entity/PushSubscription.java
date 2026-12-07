package com.catchtable.notification.entity;

import jakarta.persistence.*;
import lombok.AccessLevel;
import lombok.Getter;
import lombok.NoArgsConstructor;

import java.time.OffsetDateTime;

// 웹 푸시 구독 (브라우저 1개 = 1행). 저장은 upsert라 읽기 전용으로 쓴다
@Entity
@Table(name = "push_subscription")
@Getter
@NoArgsConstructor(access = AccessLevel.PROTECTED)
public class PushSubscription {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "member_id", nullable = false)
    private Long memberId;

    // 푸시 서비스 주소 (브라우저마다 다름)
    @Column(nullable = false, length = 1000)
    private String endpoint;

    // 본문 암호화용 브라우저 공개키
    @Column(nullable = false, length = 200)
    private String p256dh;

    // 본문 암호화용 인증 비밀값
    @Column(nullable = false, length = 100)
    private String auth;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;
}
