package com.catchtable.notification.client;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.crypto.tink.subtle.EllipticCurves;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.Signature;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.time.Clock;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

import static com.google.crypto.tink.subtle.EllipticCurves.CurveType.NIST_P256;
import static com.google.crypto.tink.subtle.EllipticCurves.PointFormatType.UNCOMPRESSED;

// VAPID(RFC 8292) Authorization 헤더 생성. 키 값은 예외 메시지·로그에 넣지 않는다
class VapidSigner {

    // 푸시 서비스 허용 최대치는 24시간
    static final Duration EXPIRY = Duration.ofHours(12);

    private static final String ALGORITHM = "SHA256withECDSAinP1363Format";  // JWS ES256 서명 형식(r||s)
    private static final Base64.Encoder BASE64 = Base64.getUrlEncoder().withoutPadding();
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String JWT_HEADER = BASE64.encodeToString(
            "{\"typ\":\"JWT\",\"alg\":\"ES256\"}".getBytes(StandardCharsets.UTF_8));

    private final ECPrivateKey privateKey;
    private final String publicKey;
    private final String subject;
    private final Clock clock;

    VapidSigner(String publicKey, String privateKey, String subject, Clock clock) {
        if (subject == null || !(subject.startsWith("mailto:") || subject.startsWith("https:"))) {
            throw new IllegalArgumentException("VAPID subject는 mailto: 또는 https:로 시작해야 합니다");
        }
        ECPublicKey verifyKey;
        try {
            byte[] publicBytes = Base64.getUrlDecoder().decode(publicKey.trim());
            verifyKey = EllipticCurves.getEcPublicKey(NIST_P256, UNCOMPRESSED, publicBytes);
            this.privateKey = EllipticCurves.getEcPrivateKey(NIST_P256, Base64.getUrlDecoder().decode(privateKey.trim()));
            this.publicKey = BASE64.encodeToString(publicBytes);
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("VAPID 키 형식이 올바르지 않습니다 (P-256, base64url)");
        }
        this.subject = subject;
        this.clock = clock;
        // 기동할 때 키 짝을 확인한다. 짝이 틀리면 모든 푸시가 403이 된다
        if (!matches(verifyKey)) {
            throw new IllegalArgumentException("VAPID 공개키와 비공개키가 짝이 맞지 않습니다");
        }
    }

    // "vapid t=<JWT>, k=<공개키>"
    String authorization(URI endpoint) {
        String audience = endpoint.getScheme() + "://" + endpoint.getHost()
                + (endpoint.getPort() == -1 ? "" : ":" + endpoint.getPort());
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("aud", audience);
        claims.put("exp", clock.instant().plus(EXPIRY).getEpochSecond());
        claims.put("sub", subject);

        String signingInput = JWT_HEADER + "." + BASE64.encodeToString(toJson(claims));
        String jwt = signingInput + "." + BASE64.encodeToString(sign(signingInput.getBytes(StandardCharsets.US_ASCII)));
        return "vapid t=" + jwt + ", k=" + publicKey;
    }

    private boolean matches(ECPublicKey verifyKey) {
        byte[] probe = "vapid-key-check".getBytes(StandardCharsets.US_ASCII);
        try {
            var verifier = Signature.getInstance(ALGORITHM);
            verifier.initVerify(verifyKey);
            verifier.update(probe);
            return verifier.verify(sign(probe));
        } catch (GeneralSecurityException e) {
            return false;
        }
    }

    private byte[] sign(byte[] data) {
        try {
            var signer = Signature.getInstance(ALGORITHM);
            signer.initSign(privateKey);
            signer.update(data);
            return signer.sign();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("VAPID 서명 실패", e);
        }
    }

    private static byte[] toJson(Map<String, Object> claims) {
        try {
            return JSON.writeValueAsBytes(claims);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
