package com.catchtable.notification.client;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.Signature;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class VapidSignerTest {

    private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    @DisplayName("Authorization 헤더는 VAPID 공개키로 검증되는 ES256 JWT와 공개키를 담는다")
    void authorizationIsVerifiableJwt() throws Exception {
        var vapid = WebPushTestKeys.generate();
        var signer = new VapidSigner(vapid.publicBase64(), vapid.privateBase64(), "mailto:ops@catchtable.test", CLOCK);

        String header = signer.authorization(URI.create("https://fcm.googleapis.com/fcm/send/abc"));

        assertThat(header).startsWith("vapid t=").endsWith(", k=" + vapid.publicBase64());
        String jwt = header.substring("vapid t=".length(), header.indexOf(", k="));
        String[] parts = jwt.split("\\.");
        assertThat(parts).hasSize(3);

        JsonNode head = decodeJson(parts[0]);
        assertThat(head.get("alg").asText()).isEqualTo("ES256");
        assertThat(head.get("typ").asText()).isEqualTo("JWT");

        JsonNode claims = decodeJson(parts[1]);
        assertThat(claims.get("aud").asText()).isEqualTo("https://fcm.googleapis.com");
        assertThat(claims.get("exp").asLong()).isEqualTo(NOW.plus(VapidSigner.EXPIRY).getEpochSecond());
        assertThat(claims.get("sub").asText()).isEqualTo("mailto:ops@catchtable.test");

        var verifier = Signature.getInstance("SHA256withECDSAinP1363Format");
        verifier.initVerify(vapid.publicKey());
        verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.US_ASCII));
        assertThat(verifier.verify(Base64.getUrlDecoder().decode(parts[2]))).isTrue();
    }

    @Test
    @DisplayName("aud는 endpoint의 scheme·host·port만 쓴다")
    void audienceKeepsExplicitPort() throws Exception {
        var vapid = WebPushTestKeys.generate();
        var signer = new VapidSigner(vapid.publicBase64(), vapid.privateBase64(), "mailto:ops@catchtable.test", CLOCK);

        String header = signer.authorization(URI.create("http://localhost:8089/push/abc?x=1"));
        String jwt = header.substring("vapid t=".length(), header.indexOf(", k="));

        assertThat(decodeJson(jwt.split("\\.")[1]).get("aud").asText()).isEqualTo("http://localhost:8089");
    }

    @Test
    @DisplayName("공개키와 비공개키가 짝이 아니면 만들 때 실패한다")
    void rejectsMismatchedKeys() {
        var a = WebPushTestKeys.generate();
        var b = WebPushTestKeys.generate();

        assertThatThrownBy(() -> new VapidSigner(a.publicBase64(), b.privateBase64(), "mailto:ops@catchtable.test", CLOCK))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageNotContaining(b.privateBase64());
    }

    @Test
    @DisplayName("키 형식이 틀리거나 subject가 mailto·https가 아니면 만들 때 실패한다")
    void rejectsInvalidConfig() {
        var vapid = WebPushTestKeys.generate();

        assertThatThrownBy(() -> new VapidSigner("not-a-key", vapid.privateBase64(), "mailto:ops@catchtable.test", CLOCK))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new VapidSigner(vapid.publicBase64(), vapid.privateBase64(), "ops@catchtable.test", CLOCK))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static JsonNode decodeJson(String part) throws Exception {
        return JSON.readTree(Base64.getUrlDecoder().decode(part));
    }
}
