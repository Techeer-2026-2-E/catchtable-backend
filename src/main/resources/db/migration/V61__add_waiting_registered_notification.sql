-- W1: 대기표(202)로 받은 웨이팅 번호 발급 알림. 고객 알림이라 알림함·NOTIFY·PUSH 모두 허용한다.
ALTER TABLE notification DROP CONSTRAINT ck_notification_type;
ALTER TABLE notification ADD CONSTRAINT ck_notification_type CHECK (
    type IN ('WAITING_CALLED', 'WAITING_EXPIRED', 'WAITING_CANCELED', 'WAITING_REGISTERED',
             'RESERVATION_CONFIRMED', 'RESERVATION_CANCELED', 'RESERVATION_CHANGED')
);

ALTER TABLE notification_job DROP CONSTRAINT ck_notification_job_notify;
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_notify CHECK (
    kind <> 'NOTIFY' OR (
        job_key IS NOT NULL AND member_id IS NOT NULL AND target_id IS NOT NULL
        AND payload IS NOT NULL
        AND event_type IN ('WAITING_CALLED', 'WAITING_EXPIRED', 'WAITING_CANCELED', 'WAITING_REGISTERED',
                           'RESERVATION_CONFIRMED', 'RESERVATION_CANCELED', 'RESERVATION_CHANGED')
    )
);

ALTER TABLE notification_job DROP CONSTRAINT ck_notification_job_push;
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_push CHECK (
    kind <> 'PUSH' OR (
        job_key IS NOT NULL AND member_id IS NOT NULL AND target_id IS NOT NULL
        AND payload IS NOT NULL
        AND event_type IN ('WAITING_CALLED', 'WAITING_EXPIRED', 'WAITING_CANCELED', 'WAITING_REGISTERED',
                           'RESERVATION_CANCELED', 'RESERVATION_CHANGED')
    )
);
