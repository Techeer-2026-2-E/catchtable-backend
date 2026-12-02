package com.catchtable.notification.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class WebPushPropertiesTest {

    @Test
    @DisplayName("VAPID 키가 하나라도 비어 있으면 꺼진다")
    void disabledWhenAnyKeyBlank() {
        var properties = new WebPushProperties();
        assertThat(properties.isEnabled()).isFalse();

        properties.setPublicKey("pub");
        properties.setPrivateKey(" ");
        assertThat(properties.isEnabled()).isFalse();

        properties.setPublicKey("");
        properties.setPrivateKey("priv");
        assertThat(properties.isEnabled()).isFalse();
    }

    @Test
    @DisplayName("공개키와 비공개키가 모두 있으면 켜진다")
    void enabledWhenBothKeysSet() {
        var properties = new WebPushProperties();
        properties.setPublicKey("pub");
        properties.setPrivateKey("priv");

        assertThat(properties.isEnabled()).isTrue();
    }
}
