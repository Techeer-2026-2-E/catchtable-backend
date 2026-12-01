-- Grafana 비즈니스 대시보드용 읽기 전용 계정. DB 소유 계정으로 한 번 실행한다.
--   cd deploy
--   docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v reader_password="$1"' _ '<암호>' < monitoring/grafana-reader.sql
-- 같은 암호를 deploy/.env의 GRAFANA_DB_PASSWORD에 넣는다.
-- 개인정보와 결제 키처럼 대시보드에 필요 없는 열은 주지 않는다. 쿼리에 새 열을 쓰면 여기도 함께 늘린다.
\set ON_ERROR_STOP on

CREATE ROLE grafana_reader LOGIN PASSWORD :'reader_password';
ALTER ROLE grafana_reader SET default_transaction_read_only = on;
ALTER ROLE grafana_reader SET statement_timeout = '10s';

SELECT format('GRANT CONNECT ON DATABASE %I TO grafana_reader', current_database()) \gexec
GRANT USAGE ON SCHEMA public TO grafana_reader;

GRANT SELECT ON waiting, store, menu, member_daily_visit, store_search_log, waiting_sse_capacity TO grafana_reader;
GRANT SELECT (id, member_id, store_id, status, created_at, confirmed_at, cancelled_at, cancellation_actor,
    checked_in_at, reservation_start_at, deposit_amount_snapshot, refund_policy_snapshot, hold_expires_at,
    approval_payment_id) ON reservation TO grafana_reader;
GRANT SELECT (id, reservation_id, amount, status, approved_at, failure_code, created_at) ON payment TO grafana_reader;
GRANT SELECT (id, status, refund_amount, requested_at, completed_at) ON payment_refund TO grafana_reader;
GRANT SELECT (payment_id, status) ON payment_status_history TO grafana_reader;
GRANT SELECT (waiting_id, event_type, occurred_at) ON waiting_event TO grafana_reader;
GRANT SELECT (id, status, updated_at) ON alimtalk_outbox TO grafana_reader;
GRANT SELECT (id, kind, status, result, finished_at) ON notification_job TO grafana_reader;
