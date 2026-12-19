package com.catchtable.notification.dto;

import com.catchtable.notification.job.NotificationStages;

// 수신 확인 본문. channel: 어디서 받았는지(SSE 탭 / PUSH 서비스 워커), 없으면 SSE
public record NotificationAckRequest(NotificationStages.Channel channel) {
}
