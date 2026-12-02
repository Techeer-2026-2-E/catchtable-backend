package com.catchtable.notification.config;

import com.catchtable.notification.client.VapidWebPushGateway;
import com.catchtable.notification.client.WebPushGateway;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

@Configuration
@EnableConfigurationProperties(WebPushProperties.class)
public class WebPushConfiguration {

    // 키가 없으면 PUSH 작업을 저장하지 않으므로 전송이 불리지 않는다. 불리면 설정 오류로 본다
    @Bean
    public WebPushGateway webPushGateway(WebPushProperties properties, Clock clock) {
        if (!properties.isEnabled()) {
            return (subscription, body, ttl, topic) -> {
                throw new IllegalStateException("웹 푸시가 꺼져 있습니다 (VAPID 키 없음)");
            };
        }
        return new VapidWebPushGateway(properties, clock, Duration.ofSeconds(3), Duration.ofSeconds(5));
    }
}
