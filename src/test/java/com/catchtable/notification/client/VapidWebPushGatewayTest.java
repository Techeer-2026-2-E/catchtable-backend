package com.catchtable.notification.client;

import com.catchtable.notification.client.WebPushGateway.Outcome;
import com.catchtable.notification.client.WebPushGateway.Subscription;
import com.catchtable.notification.config.WebPushProperties;
import com.google.crypto.tink.apps.webpush.WebPushHybridDecrypt;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

class VapidWebPushGatewayTest {

    private static final Duration CONNECT_TIMEOUT = Duration.ofMillis(500);
    private static final Duration REQUEST_TIMEOUT = Duration.ofMillis(500);

    private final WebPushTestKeys vapid = WebPushTestKeys.generate();
    private final WebPushTestKeys browser = WebPushTestKeys.generate();
    private final byte[] authSecret = randomBytes(16);

    private final AtomicInteger status = new AtomicInteger(201);
    private final AtomicInteger delayMillis = new AtomicInteger(0);
    private final AtomicInteger requests = new AtomicInteger(0);
    private final AtomicReference<Headers> lastHeaders = new AtomicReference<>();
    private final AtomicReference<byte[]> lastBody = new AtomicReference<>();

    private HttpServer server;
    private VapidWebPushGateway gateway;

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setExecutor(Executors.newCachedThreadPool());
        server.createContext("/push", exchange -> {
            requests.incrementAndGet();
            lastHeaders.set(exchange.getRequestHeaders());
            lastBody.set(exchange.getRequestBody().readAllBytes());
            sleep(delayMillis.get());
            exchange.sendResponseHeaders(status.get(), -1);
            exchange.close();
        });
        server.start();

        var properties = new WebPushProperties();
        properties.setPublicKey(vapid.publicBase64());
        properties.setPrivateKey(vapid.privateBase64());
        properties.setSubject("mailto:ops@catchtable.test");
        gateway = new VapidWebPushGateway(properties, Clock.systemUTC(), CONNECT_TIMEOUT, REQUEST_TIMEOUT);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    @ParameterizedTest
    @CsvSource({"201,SENT", "202,SENT", "404,GONE", "410,GONE", "429,RETRY", "500,RETRY", "503,RETRY",
            "400,REJECTED", "413,REJECTED", "403,VAPID_REJECTED", "401,REJECTED"})
    @DisplayName("푸시 서비스 응답 코드를 결과로 바꾼다")
    void mapsStatus(int code, Outcome expected) {
        assertThat(VapidWebPushGateway.outcomeOf(code)).isEqualTo(expected);
    }

    @Test
    @DisplayName("브라우저 키로 풀리는 암호문과 TTL·Topic·VAPID 헤더를 보낸다")
    void sendsEncryptedBodyWithHeaders() throws Exception {
        byte[] body = "{\"title\":\"웨이팅 호출\"}".getBytes(StandardCharsets.UTF_8);

        Outcome outcome = gateway.send(subscription(), body, Duration.ofSeconds(90), "abc123");

        assertThat(outcome).isEqualTo(Outcome.SENT);
        Headers headers = lastHeaders.get();
        assertThat(headers.getFirst("TTL")).isEqualTo("90");
        assertThat(headers.getFirst("Topic")).isEqualTo("abc123");
        assertThat(headers.getFirst("Content-Encoding")).isEqualTo("aes128gcm");
        assertThat(headers.getFirst("Authorization"))
                .startsWith("vapid t=").endsWith(", k=" + vapid.publicBase64());

        byte[] plain = new WebPushHybridDecrypt.Builder()
                .withAuthSecret(authSecret)
                .withRecipientPublicKey(browser.publicBytes())
                .withRecipientPrivateKey(browser.privateKey())
                .build()
                .decrypt(lastBody.get(), null);
        assertThat(plain).isEqualTo(body);
    }

    @Test
    @DisplayName("Topic이 32자를 넘거나 허용 문자가 아니면 헤더를 넣지 않는다")
    void skipsInvalidTopic() {
        gateway.send(subscription(), new byte[]{1}, Duration.ofDays(1), "a".repeat(33));
        assertThat(lastHeaders.get().containsKey("Topic")).isFalse();

        gateway.send(subscription(), new byte[]{1}, Duration.ofDays(1), "with-hyphen:colon");
        assertThat(lastHeaders.get().containsKey("Topic")).isFalse();
    }

    @Test
    @DisplayName("응답이 타임아웃을 넘으면 재시도 대상이다")
    void timeoutIsRetry() {
        delayMillis.set((int) REQUEST_TIMEOUT.toMillis() * 4);

        assertThat(gateway.send(subscription(), new byte[]{1}, Duration.ofDays(1), null)).isEqualTo(Outcome.RETRY);
    }

    @Test
    @DisplayName("연결이 안 되면 재시도 대상이다")
    void connectionFailureIsRetry() throws IOException {
        int closedPort;
        try (var socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        var target = new Subscription("http://localhost:" + closedPort + "/push/x",
                browser.publicBase64(), WebPushTestKeys.base64(authSecret));

        assertThat(gateway.send(target, new byte[]{1}, Duration.ofDays(1), null)).isEqualTo(Outcome.RETRY);
    }

    @Test
    @DisplayName("구독 키가 잘못되면 보내지 않고 그 구독만 실패다")
    void invalidSubscriptionKeyIsRejectedWithoutRequest() {
        var target = new Subscription(endpoint(), "not-a-key", WebPushTestKeys.base64(authSecret));

        assertThat(gateway.send(target, new byte[]{1}, Duration.ofDays(1), null)).isEqualTo(Outcome.REJECTED);
        assertThat(requests.get()).isZero();
    }

    @Test
    @DisplayName("구독 toString에는 암호화 키가 나오지 않는다")
    void subscriptionToStringHidesKeys() {
        var target = subscription();

        assertThat(target.toString())
                .doesNotContain(target.p256dh())
                .doesNotContain(target.auth())
                .doesNotContain("/push/");
    }

    private Subscription subscription() {
        return new Subscription(endpoint(), browser.publicBase64(), WebPushTestKeys.base64(authSecret));
    }

    private String endpoint() {
        return "http://localhost:" + server.getAddress().getPort() + "/push/test-subscription";
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }

    private static void sleep(int millis) {
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
