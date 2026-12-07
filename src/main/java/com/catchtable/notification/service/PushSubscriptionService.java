package com.catchtable.notification.service;

import com.catchtable.global.exception.BusinessException;
import com.catchtable.global.exception.ErrorCode;
import com.catchtable.member.entity.Member;
import com.catchtable.member.entity.UserType;
import com.catchtable.member.repository.MemberRepository;
import com.catchtable.notification.config.WebPushProperties;
import com.catchtable.notification.dto.PushSubscriptionRequest;
import com.catchtable.notification.dto.VapidKeyResponse;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import com.google.crypto.tink.subtle.EllipticCurves;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.URI;
import java.net.URISyntaxException;
import java.security.GeneralSecurityException;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import static com.google.crypto.tink.subtle.EllipticCurves.CurveType.NIST_P256;
import static com.google.crypto.tink.subtle.EllipticCurves.PointFormatType.UNCOMPRESSED;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class PushSubscriptionService {

    // 서버가 이 주소로 요청을 보내므로 알려진 푸시 서비스만 허용한다 (임의 주소 요청 방지)
    private static final Set<String> ALLOWED_HOSTS = Set.of(
            "fcm.googleapis.com",                   // Chrome·Edge(일부)
            "updates.push.services.mozilla.com");   // Firefox
    private static final List<String> ALLOWED_HOST_SUFFIXES = List.of(
            ".push.apple.com",                      // Safari
            ".notify.windows.com");                 // Edge(Windows)
    private static final int AUTH_SECRET_BYTES = 16;

    private final PushSubscriptionRepository subscriptionRepository;
    private final MemberRepository memberRepository;
    private final WebPushProperties properties;
    private final Clock clock;

    public VapidKeyResponse vapidPublicKey() {
        return properties.isEnabled()
                ? new VapidKeyResponse(true, properties.getPublicKey().trim())
                : VapidKeyResponse.disabled();
    }

    // 같은 브라우저는 한 행. 다른 회원이 로그인해 구독하면 회원이 바뀐다
    @Transactional
    public void subscribe(Long memberId, PushSubscriptionRequest request) {
        requireCustomer(memberId);
        if (!isAllowedEndpoint(request.endpoint())
                || !isValidKeys(request.keys().p256dh(), request.keys().auth())) {
            throw new BusinessException(ErrorCode.INVALID_PUSH_SUBSCRIPTION);
        }
        subscriptionRepository.upsert(memberId, request.endpoint(), request.keys().p256dh(),
                request.keys().auth(), OffsetDateTime.now(clock));
    }

    // 본인 것만 지운다. 없거나 남의 것이어도 성공 (로그아웃 때 회원 유형과 관계없이 호출)
    @Transactional
    public void unsubscribe(Long memberId, String endpoint) {
        subscriptionRepository.deleteByMemberIdAndEndpoint(memberId, endpoint);
    }

    static boolean isAllowedEndpoint(String endpoint) {
        URI uri;
        try {
            uri = new URI(endpoint);
        } catch (URISyntaxException e) {
            return false;
        }
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getPort() != -1
                || uri.getRawUserInfo() != null || uri.getHost() == null) {
            return false;
        }
        String host = uri.getHost().toLowerCase(Locale.ROOT);
        return ALLOWED_HOSTS.contains(host) || ALLOWED_HOST_SUFFIXES.stream().anyMatch(host::endsWith);
    }

    // p256dh는 P-256 공개키 점, auth는 16바이트. 틀리면 모든 푸시가 암호화 단계에서 실패한다
    static boolean isValidKeys(String p256dh, String auth) {
        try {
            EllipticCurves.getEcPublicKey(NIST_P256, UNCOMPRESSED, Base64.getUrlDecoder().decode(p256dh));
            return Base64.getUrlDecoder().decode(auth).length == AUTH_SECRET_BYTES;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            return false;
        }
    }

    private void requireCustomer(Long memberId) {
        Member member = memberRepository.findById(memberId)
                .orElseThrow(() -> new BusinessException(ErrorCode.MEMBER_NOT_FOUND));
        if (member.getUserType() != UserType.CUSTOMER) {
            throw new BusinessException(ErrorCode.FORBIDDEN_MEMBER_TYPE);
        }
    }
}
