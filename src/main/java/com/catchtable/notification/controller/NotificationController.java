package com.catchtable.notification.controller;

import com.catchtable.notification.job.NotificationReplayer;
import com.catchtable.notification.service.NotificationService;
import lombok.RequiredArgsConstructor;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/user/notifications")
public class NotificationController {

    private final NotificationService notificationService;

    // EventSource는 헤더를 못 보내므로 P1 임시 식별값을 쿼리로 받는다
    @GetMapping(value = "/subscribe", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    // 재연결이면 브라우저가 Last-Event-ID 헤더를 보낸다. 새 EventSource는 쿼리 lastEventId로 넘길 수 있다 (N2)
    public SseEmitter subscribe(@RequestParam Long memberId,
                                @RequestHeader(value = "Last-Event-ID", required = false) String lastEventIdHeader,
                                @RequestParam(required = false) String lastEventId)
    {
        return notificationService.subscribe(memberId, NotificationReplayer.lastEventId(lastEventIdHeader, lastEventId));
    }
}
