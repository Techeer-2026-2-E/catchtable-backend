package com.catchtable.notification.controller;

import com.catchtable.notification.client.WebPushTestKeys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

import java.security.SecureRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// 각 테스트는 롤백된다
@SpringBootTest
@AutoConfigureMockMvc
@Transactional
class UserPushSubscriptionControllerTest {

    private static final String PATH = "/api/user/members/me/push-subscriptions";
    private static final String ENDPOINT = "https://fcm.googleapis.com/fcm/send/test-endpoint";

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;

    private final String p256dh = WebPushTestKeys.generate().publicBase64();
    private final String auth = WebPushTestKeys.base64(randomBytes(16));
    private Long customerId;
    private Long otherCustomerId;
    private Long ownerId;

    @BeforeEach
    void setUp() {
        customerId = insertMember("고객", "CUSTOMER");
        otherCustomerId = insertMember("다른 고객", "CUSTOMER");
        ownerId = insertMember("점주", "OWNER");
    }

    @Test
    @DisplayName("구독을 저장하고 삭제하면 행이 생겼다가 없어진다")
    void saveThenDelete() throws Exception {
        subscribe(customerId, ENDPOINT, p256dh, auth).andExpect(status().isNoContent());
        assertThat(rows(customerId)).isOne();

        unsubscribe(customerId, ENDPOINT).andExpect(status().isNoContent());
        assertThat(rows(customerId)).isZero();
    }

    @Test
    @DisplayName("같은 구독을 다시 저장해도 한 행이다")
    void resubscribeKeepsOneRow() throws Exception {
        subscribe(customerId, ENDPOINT, p256dh, auth).andExpect(status().isNoContent());
        subscribe(customerId, ENDPOINT, p256dh, auth).andExpect(status().isNoContent());

        assertThat(rows(customerId)).isOne();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "https://fcm.googleapis.com/fcm/send/abc",
            "https://updates.push.services.mozilla.com/wpush/v2/abc",
            "https://web.push.apple.com/abc",
            "https://wns2-par02p.notify.windows.com/w/?token=abc"})
    @DisplayName("알려진 푸시 서비스 주소는 저장한다")
    void acceptsKnownHosts(String endpoint) throws Exception {
        subscribe(customerId, endpoint, p256dh, auth).andExpect(status().isNoContent());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "http://fcm.googleapis.com/fcm/send/abc",           // https 아님
            "https://169.254.169.254/latest/meta-data",         // 내부 주소
            "https://localhost/push",
            "https://evil.example.com/push",
            "https://fcm.googleapis.com.evil.example/push",     // 앞부분만 같음
            "https://evilpush.apple.com/abc",                   // 점 없이 끝부분만 같음
            "https://fcm.googleapis.com:8443/fcm/send/abc",     // 포트 지정
            "https://user@fcm.googleapis.com/fcm/send/abc",     // 사용자 정보
            "not a url"})
    @DisplayName("https가 아니거나 알려진 푸시 서비스가 아니면 400이다")
    void rejectsUnknownEndpoint(String endpoint) throws Exception {
        subscribe(customerId, endpoint, p256dh, auth)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PUSH_SUBSCRIPTION"));
        assertThat(rows(customerId)).isZero();
    }

    @Test
    @DisplayName("브라우저 키 형식이 틀리면 400이다")
    void rejectsInvalidKeys() throws Exception {
        subscribe(customerId, ENDPOINT, "not-a-point", auth)
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PUSH_SUBSCRIPTION"));
        subscribe(customerId, ENDPOINT, p256dh, WebPushTestKeys.base64(randomBytes(8)))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_PUSH_SUBSCRIPTION"));
        assertThat(rows(customerId)).isZero();
    }

    @Test
    @DisplayName("필수 값이 없으면 400이다")
    void rejectsMissingFields() throws Exception {
        mockMvc.perform(put(PATH).header("X-Member-Id", customerId)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"endpoint\":\"" + ENDPOINT + "\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value("INVALID_INPUT"));
    }

    @Test
    @DisplayName("다른 회원의 구독을 지우려 하면 204지만 지워지지 않는다")
    void deleteOtherMembersIsNoop() throws Exception {
        subscribe(customerId, ENDPOINT, p256dh, auth).andExpect(status().isNoContent());

        unsubscribe(otherCustomerId, ENDPOINT).andExpect(status().isNoContent());

        assertThat(rows(customerId)).isOne();
    }

    @Test
    @DisplayName("점주는 구독을 저장할 수 없고, 삭제는 204다")
    void ownerCannotSubscribe() throws Exception {
        subscribe(ownerId, ENDPOINT, p256dh, auth)
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("FORBIDDEN_MEMBER_TYPE"));
        unsubscribe(ownerId, ENDPOINT).andExpect(status().isNoContent());
    }

    @Test
    @DisplayName("헤더가 없으면 401이다")
    void requiresHeader() throws Exception {
        mockMvc.perform(put(PATH).contentType(MediaType.APPLICATION_JSON).content(body(ENDPOINT, p256dh, auth)))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.code").value("UNAUTHORIZED"));
    }

    @Test
    @DisplayName("VAPID 키가 없는 기본 설정이면 꺼짐과 빈 공개키를 돌려준다")
    void vapidKeyDisabledByDefault() throws Exception {
        mockMvc.perform(get("/api/user/push/vapid-public-key"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.publicKey").doesNotExist());
    }

    private ResultActions subscribe(Long memberId, String endpoint, String p256dh, String auth) throws Exception {
        return mockMvc.perform(put(PATH).header("X-Member-Id", memberId)
                .contentType(MediaType.APPLICATION_JSON)
                .content(body(endpoint, p256dh, auth)));
    }

    private ResultActions unsubscribe(Long memberId, String endpoint) throws Exception {
        return mockMvc.perform(delete(PATH).header("X-Member-Id", memberId)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"endpoint\":\"" + endpoint + "\"}"));
    }

    private static String body(String endpoint, String p256dh, String auth) {
        return """
                {"endpoint":"%s","keys":{"p256dh":"%s","auth":"%s"}}""".formatted(endpoint, p256dh, auth);
    }

    private int rows(Long memberId) {
        return jdbc.queryForObject("SELECT count(*) FROM push_subscription WHERE member_id = ?",
                Integer.class, memberId);
    }

    private Long insertMember(String name, String type) {
        return jdbc.queryForObject("""
                INSERT INTO member (name, phone, user_type) VALUES (?, '010-0000-0000', ?)
                RETURNING id""", Long.class, name, type);
    }

    private static byte[] randomBytes(int size) {
        byte[] bytes = new byte[size];
        new SecureRandom().nextBytes(bytes);
        return bytes;
    }
}
