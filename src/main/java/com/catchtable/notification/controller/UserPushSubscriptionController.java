package com.catchtable.notification.controller;

import com.catchtable.global.auth.LoginMember;
import com.catchtable.notification.dto.PushSubscriptionRequest;
import com.catchtable.notification.dto.PushUnsubscribeRequest;
import com.catchtable.notification.dto.VapidKeyResponse;
import com.catchtable.notification.service.PushSubscriptionService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
public class UserPushSubscriptionController {

    private final PushSubscriptionService subscriptionService;

    /** VAPID 공개키 (구독할 때 applicationServerKey로 사용). 꺼져 있으면 enabled=false */
    @GetMapping("/api/user/push/vapid-public-key")
    public ResponseEntity<VapidKeyResponse> vapidPublicKey() {
        return ResponseEntity.ok(subscriptionService.vapidPublicKey());
    }

    /** 웹 푸시 구독 저장 (같은 endpoint면 갱신) */
    @PutMapping("/api/user/members/me/push-subscriptions")
    public ResponseEntity<Void> subscribe(@LoginMember Long memberId,
                                          @Valid @RequestBody PushSubscriptionRequest request) {
        subscriptionService.subscribe(memberId, request);
        return ResponseEntity.noContent().build();
    }

    /** 웹 푸시 구독 삭제 (로그아웃·구독 해제, 본인 것만) */
    @DeleteMapping("/api/user/members/me/push-subscriptions")
    public ResponseEntity<Void> unsubscribe(@LoginMember Long memberId,
                                            @Valid @RequestBody PushUnsubscribeRequest request) {
        subscriptionService.unsubscribe(memberId, request.endpoint());
        return ResponseEntity.noContent().build();
    }
}
