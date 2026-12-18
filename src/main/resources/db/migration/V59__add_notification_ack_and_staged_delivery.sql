-- 단계적 전달 (notification.staged.enabled=true에서만 쓴다)
-- 고객이 알림을 받았다고 확인한 시각·경로. 첫 확인만 남긴다
ALTER TABLE notification ADD COLUMN acked_at TIMESTAMPTZ;
ALTER TABLE notification ADD COLUMN ack_channel VARCHAR(8);
ALTER TABLE notification ADD CONSTRAINT ck_notification_ack_channel
    CHECK (ack_channel IS NULL OR ack_channel IN ('SSE', 'PUSH'));

-- 이 시각 전에는 가져가지 않는다. NULL = 바로(기존 동작).
-- 단계 대기 중인 웹 푸시는 앞 단계(SSE)가 끝나기 전까지 먼 미래(9999-12-31)로 둔다
ALTER TABLE notification_job ADD COLUMN not_before TIMESTAMPTZ;

-- 단계적 전달의 호출 알림톡이 어느 알림의 마지막 단계인지 (확인되면 보내지 않는다)
ALTER TABLE alimtalk_outbox ADD COLUMN notification_id BIGINT REFERENCES notification (id) ON DELETE SET NULL;
CREATE INDEX idx_alimtalk_outbox_notification ON alimtalk_outbox (notification_id) WHERE notification_id IS NOT NULL;
