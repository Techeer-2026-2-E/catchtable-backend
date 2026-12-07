package com.catchtable.notification.config;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.StringUtils;

// VAPID 키(base64url). 비공개키 값은 로그에 남기지 않는다
@Getter
@Setter
@ConfigurationProperties(prefix = "webpush")
public class WebPushProperties {
    private String publicKey = "";
    private String privateKey = "";
    // 푸시 서비스가 문제 시 연락할 주소 (mailto: 또는 https:)
    private String subject = "mailto:admin@example.com";

    // 키가 하나라도 없으면 웹 푸시를 끈다 (PUSH 작업도 저장하지 않음)
    public boolean isEnabled() {
        return StringUtils.hasText(publicKey) && StringUtils.hasText(privateKey);
    }
}
