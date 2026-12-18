package com.catchtable.notification.service;


import com.catchtable.notification.job.NotificationCluster;
import com.catchtable.notification.job.NotificationReplayer;
import com.catchtable.notification.repository.SseEmitterRepository;
import com.catchtable.notification.job.SseTransportConfiguration;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;

// SSE 연결 받기만 한다. 알림 전송은 NotificationJobWorker가 한다
@Slf4j
@Service
@RequiredArgsConstructor
public class NotificationService {

    private static final long TIMEOUT_MILLIS=30*60*1000L;
    private final SseEmitterRepository emitterRepository;
    private final NotificationCluster cluster;
    private final NotificationReplayer replayer;

    public SseEmitter subscribe(Long memberId)
    {
        return subscribe(memberId, null);
    }

    // lastEventId: 재연결한 구독이 마지막으로 받은 고객 알림 id (N2, 켜져 있을 때만 재전송)
    public SseEmitter subscribe(Long memberId, Long lastEventId)
    {
        SseEmitter emitter=new SseEmitter(TIMEOUT_MILLIS);
        Runnable remove = () -> {
            emitterRepository.delete(memberId, emitter);
            cluster.disconnected(memberId); // 이 앱에 남은 연결이 없으면 연결 행을 바로 지운다
        };
        emitter.onCompletion(remove);
        emitter.onTimeout(emitter::complete);
        emitter.onError(e -> remove.run());

        SseTransportConfiguration.onSubscriptionReady(() -> {
            emitterRepository.save(memberId, emitter);
            cluster.registerSoon(memberId); // 다른 앱이 만든 이 수신자의 작업을 이 앱이 가져가게 한다. DB는 갱신 스레드가 쓴다
            replayer.replayAsync(memberId, lastEventId, emitter); // 실시간 대상에 들어간 뒤라 그 사이 알림도 빠지지 않는다
        }, remove);
        var connect = SseEmitter.event();
        String connectId = replayer.connectId(memberId, lastEventId); // N2: 재접속 기준. 꺼져 있으면 id 없음(기존)
        if (connectId != null) connect.id(connectId);
        send(memberId, emitter, connect.name("connect").data("connected"));

        return emitter;
    }

    private boolean send(Long memberId, SseEmitter emitter, SseEmitter.SseEventBuilder event)
    {
        try {
            emitter.send(event);
            return true;
        } catch (IOException | IllegalStateException e) {
            emitterRepository.delete(memberId, emitter);
            return false;
        }
    }
}
