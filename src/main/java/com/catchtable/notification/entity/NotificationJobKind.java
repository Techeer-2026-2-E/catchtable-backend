package com.catchtable.notification.entity;

// 전송 작업 종류 (전송 스레드: NOTIFY 전용 / REFRESH·QUEUE 전용 / PUSH 전용)
public enum NotificationJobKind {
    NOTIFY,   // 고객 알림 6종, 수신자 1명당 1행
    REFRESH,  // 점주 대기 목록 갱신, 매장당 PENDING 1개
    QUEUE,    // 순번 변경, 매장·날짜당 PENDING 1개
    PUSH,     // 웹 푸시 대상 고객 알림, NOTIFY와 같은 값 + job_key ':PUSH'
    REFRESH_APP, // 앱 간 전달(N1): 점주 연결이 있는 다른 앱 몫의 REFRESH (instance_id 지정)
    QUEUE_APP    // 앱 간 전달(N1): 손님 연결이 있는 다른 앱 몫의 QUEUE (instance_id 지정)
}
