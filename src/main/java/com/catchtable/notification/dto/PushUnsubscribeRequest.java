package com.catchtable.notification.dto;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

// endpoint를 URL에 넣으면 접근 로그에 남으므로 본문으로 받는다
public record PushUnsubscribeRequest(
        @NotBlank @Size(max = 1000) String endpoint
) {
}
