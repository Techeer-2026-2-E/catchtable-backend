package com.catchtable.notification.client;

import com.google.crypto.tink.subtle.EllipticCurves;

import java.math.BigInteger;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.ECPublicKey;
import java.util.Arrays;
import java.util.Base64;

import static com.google.crypto.tink.subtle.EllipticCurves.CurveType.NIST_P256;
import static com.google.crypto.tink.subtle.EllipticCurves.PointFormatType.UNCOMPRESSED;

// 테스트용 P-256 키 쌍 (VAPID 키, 브라우저 구독 키 모두 같은 형식)
public record WebPushTestKeys(KeyPair keyPair, byte[] publicBytes, byte[] privateBytes) {

    public static WebPushTestKeys generate() {
        try {
            KeyPair keyPair = EllipticCurves.generateKeyPair(NIST_P256);
            byte[] publicBytes = EllipticCurves.pointEncode(
                    NIST_P256, UNCOMPRESSED, ((ECPublicKey) keyPair.getPublic()).getW());
            byte[] privateBytes = fixed32(((ECPrivateKey) keyPair.getPrivate()).getS());
            return new WebPushTestKeys(keyPair, publicBytes, privateBytes);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    public String publicBase64() {
        return base64(publicBytes);
    }

    public String privateBase64() {
        return base64(privateBytes);
    }

    public ECPublicKey publicKey() {
        return (ECPublicKey) keyPair.getPublic();
    }

    public ECPrivateKey privateKey() {
        return (ECPrivateKey) keyPair.getPrivate();
    }

    public static String base64(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    // BigInteger는 앞의 0이 빠지거나 부호 바이트가 붙으므로 32바이트로 맞춘다
    private static byte[] fixed32(BigInteger value) {
        byte[] raw = value.toByteArray();
        if (raw.length >= 32) {
            return Arrays.copyOfRange(raw, raw.length - 32, raw.length);
        }
        byte[] fixed = new byte[32];
        System.arraycopy(raw, 0, fixed, 32 - raw.length, raw.length);
        return fixed;
    }
}
