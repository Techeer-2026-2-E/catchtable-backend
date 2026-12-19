-- V58 바로잡기: REFRESH·QUEUE 합치기 고유 인덱스를 V40.2 정의로 되돌린다.
-- V58은 이 인덱스 조건에 instance_id IS NULL을 더해, 이전 JAR(origin/dev)의 ON CONFLICT 추론이 실패했다(업무 TX 롤백).
-- 앱 몫 작업은 별도 kind(REFRESH_APP·QUEUE_APP)로 두어 원래 인덱스와 겹치지 않게 한다.
-- 다른 마이그레이션(V59~V62)과 순서 의존이 없다.

ALTER TABLE notification_job DROP CONSTRAINT ck_notification_job_kind;
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_kind
    CHECK (kind IN ('NOTIFY', 'REFRESH', 'QUEUE', 'PUSH', 'REFRESH_APP', 'QUEUE_APP'));

-- 이미 만들어진 앱 몫 작업을 새 kind로 옮긴다
ALTER TABLE notification_job DROP CONSTRAINT ck_notification_job_instance;
UPDATE notification_job SET kind = kind || '_APP' WHERE instance_id IS NOT NULL AND kind IN ('REFRESH', 'QUEUE');
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_instance CHECK (
    (kind IN ('REFRESH_APP', 'QUEUE_APP')) = (instance_id IS NOT NULL)
);
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_refresh_app CHECK (
    kind <> 'REFRESH_APP' OR (store_id IS NOT NULL AND job_key IS NULL)
);
ALTER TABLE notification_job ADD CONSTRAINT ck_notification_job_queue_app CHECK (
    kind <> 'QUEUE_APP' OR (store_id IS NOT NULL AND waiting_date IS NOT NULL AND job_key IS NULL)
);

DROP INDEX uq_notification_job_refresh_pending;
DROP INDEX uq_notification_job_refresh_pending_instance;
DROP INDEX uq_notification_job_queue_pending;
DROP INDEX uq_notification_job_queue_pending_instance;

-- V40.2와 같은 정의
CREATE UNIQUE INDEX uq_notification_job_refresh_pending
    ON notification_job (store_id)
    WHERE kind = 'REFRESH' AND status = 'PENDING';
CREATE UNIQUE INDEX uq_notification_job_queue_pending
    ON notification_job (store_id, waiting_date)
    WHERE kind = 'QUEUE' AND status = 'PENDING';

-- 앱 몫 작업 합치기
CREATE UNIQUE INDEX uq_notification_job_refresh_app_pending
    ON notification_job (store_id, instance_id)
    WHERE kind = 'REFRESH_APP' AND status = 'PENDING';
CREATE UNIQUE INDEX uq_notification_job_queue_app_pending
    ON notification_job (store_id, waiting_date, instance_id)
    WHERE kind = 'QUEUE_APP' AND status = 'PENDING';
