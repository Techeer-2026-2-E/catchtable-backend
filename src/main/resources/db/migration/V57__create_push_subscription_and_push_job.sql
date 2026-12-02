-- 웹 푸시 구독. 브라우저(endpoint)마다 1행, 회원당 여러 행
-- 같은 브라우저에서 다른 회원이 구독하면 upsert로 회원을 바꾼다
CREATE TABLE push_subscription (
    id          BIGSERIAL     PRIMARY KEY,
    member_id   BIGINT        NOT NULL REFERENCES member (id) ON DELETE CASCADE,
    endpoint    VARCHAR(1000) NOT NULL,
    p256dh      VARCHAR(200)  NOT NULL,
    auth        VARCHAR(100)  NOT NULL,
    created_at  TIMESTAMPTZ   NOT NULL,
    updated_at  TIMESTAMPTZ   NOT NULL,

    CONSTRAINT uq_push_subscription_endpoint UNIQUE (endpoint)
);

-- 보낼 때 회원의 구독 조회
CREATE INDEX idx_push_subscription_member ON push_subscription (member_id);

-- PUSH: 웹 푸시 대상 고객 알림, NOTIFY와 같은 값 + job_key 뒤에 ':PUSH'
-- 기존 idx_notification_job_pending (kind, id)로 가져가고, 회원·매장 순서 조건은 걸지 않는다
ALTER TABLE notification_job DROP CONSTRAINT ck_notification_job_kind;
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_kind
    CHECK (kind IN ('NOTIFY', 'REFRESH', 'QUEUE', 'PUSH'));

ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_push CHECK (
    kind <> 'PUSH' OR (
        job_key IS NOT NULL AND member_id IS NOT NULL AND target_id IS NOT NULL
        AND payload IS NOT NULL
        AND event_type IN ('WAITING_CALLED', 'WAITING_EXPIRED', 'WAITING_CANCELED',
                           'RESERVATION_CANCELED', 'RESERVATION_CHANGED')
    )
);
