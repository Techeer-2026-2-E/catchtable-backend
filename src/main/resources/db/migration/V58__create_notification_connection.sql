-- 앱 간 알림 전달 (notification.cluster.enabled=true에서만 쓴다)
-- 어느 앱(instance_id)에 어느 수신자(member_id, 고객·점주 공통)의 SSE 연결이 있는지.
-- 앱이 5초마다 seen_at을 갱신하고, 15초 넘게 갱신되지 않은 행은 죽은 앱의 것으로 보고 무시한다.
CREATE TABLE notification_connection (
    member_id    BIGINT       NOT NULL,
    instance_id  VARCHAR(64)  NOT NULL,
    seen_at      TIMESTAMPTZ  NOT NULL,
    PRIMARY KEY (member_id, instance_id)
);

-- 앱별 갱신·정리, 앱 생존 확인
CREATE INDEX idx_notification_connection_instance
    ON notification_connection (instance_id, seen_at);

-- REFRESH·QUEUE를 처리한 앱이 연결을 가진 다른 앱 몫으로 만드는 작업. 그 앱만 가져간다.
ALTER TABLE notification_job ADD COLUMN instance_id VARCHAR(64);
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_instance
    CHECK (instance_id IS NULL OR kind IN ('REFRESH', 'QUEUE'));

-- 합치기는 원래 작업과 앱별 작업을 따로 한다
DROP INDEX uq_notification_job_refresh_pending;
CREATE UNIQUE INDEX uq_notification_job_refresh_pending
    ON notification_job (store_id)
    WHERE kind = 'REFRESH' AND status = 'PENDING' AND instance_id IS NULL;
CREATE UNIQUE INDEX uq_notification_job_refresh_pending_instance
    ON notification_job (store_id, instance_id)
    WHERE kind = 'REFRESH' AND status = 'PENDING' AND instance_id IS NOT NULL;

DROP INDEX uq_notification_job_queue_pending;
CREATE UNIQUE INDEX uq_notification_job_queue_pending
    ON notification_job (store_id, waiting_date)
    WHERE kind = 'QUEUE' AND status = 'PENDING' AND instance_id IS NULL;
CREATE UNIQUE INDEX uq_notification_job_queue_pending_instance
    ON notification_job (store_id, waiting_date, instance_id)
    WHERE kind = 'QUEUE' AND status = 'PENDING' AND instance_id IS NOT NULL;
