package com.catchtable.notification.service;

import com.catchtable.member.repository.MemberRepository;
import com.catchtable.notification.config.WebPushProperties;
import com.catchtable.notification.repository.PushSubscriptionRepository;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Clock;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class PushSubscriptionServiceTest {

    @Test
    @DisplayName("VAPID 키가 있으면 켜짐과 공개키를 돌려준다 (비공개키는 내보내지 않음)")
    void vapidKeyEnabled() {
        var properties = new WebPushProperties();
        properties.setPublicKey("public-key");
        properties.setPrivateKey("private-key");
        var service = new PushSubscriptionService(mock(PushSubscriptionRepository.class),
                mock(MemberRepository.class), properties, Clock.systemUTC());

        var response = service.vapidPublicKey();

        assertThat(response.enabled()).isTrue();
        assertThat(response.publicKey()).isEqualTo("public-key");
        assertThat(response.toString()).doesNotContain("private-key");
    }
}
