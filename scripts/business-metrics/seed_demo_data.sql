-- 비즈니스 대시보드 시연 데이터: 최근 180일과 오늘 최근 1시간.
-- 이름에 demo가 들어간 빈 시연 DB에서 슈퍼유저로만 실행한다. 운영과 공용 DB에서 실행하지 않는다.
--   psql -d catchtable_demo -f scripts/business-metrics/seed_demo_data.sql
-- 트리거와 외래 키 검사를 끄고 넣으므로 값 사이의 정합성은 이 스크립트가 직접 맞춘다.
-- 검색 기록은 21일 전에 동의어(synonyms.txt의 파스타, 오마카세, 주꾸미)를 추가한 상황을 흉내 낸다.
\set ON_ERROR_STOP on

DO $$
BEGIN
    IF current_database() NOT LIKE '%demo%' THEN
        RAISE EXCEPTION '이름에 demo가 들어간 시연 DB에서만 실행한다: %', current_database();
    END IF;
    IF EXISTS (SELECT 1 FROM member) THEN
        RAISE EXCEPTION '빈 시연 DB에서만 실행한다';
    END IF;
END $$;

BEGIN;
SET LOCAL session_replication_role = replica;
SELECT setseed(0.42);

CREATE TEMP TABLE cfg AS
SELECT (now() AT TIME ZONE 'Asia/Seoul')::date AS today,
       (now() AT TIME ZONE 'Asia/Seoul')::date - 180 AS first_day,
       (now() AT TIME ZONE 'Asia/Seoul')::date - 21 AS synonym_day;

-- 회원: 고객 20,000명, 점주 60명
INSERT INTO member (name, phone, user_type, created_at, updated_at)
SELECT '시연 고객 ' || g, format('010-0%s', lpad(g::text, 7, '0')), 'CUSTOMER', t, t
FROM generate_series(1, 20000) g,
     LATERAL (SELECT ((SELECT first_day FROM cfg) - 30 + (random() * 200)::int + g * 0)::timestamp
                     AT TIME ZONE 'Asia/Seoul' AS t) j;
INSERT INTO member (name, phone, user_type, created_at, updated_at)
SELECT '시연 점주 ' || g, format('010-1000-%s', lpad(g::text, 4, '0')), 'OWNER', now(), now()
FROM generate_series(1, 60) g;

CREATE TEMP TABLE cust AS
SELECT id, row_number() OVER (ORDER BY id) AS n, 0.2 + random() AS act FROM member WHERE user_type = 'CUSTOMER';
CREATE TEMP TABLE own AS
SELECT id, row_number() OVER (ORDER BY id) AS n FROM member WHERE user_type = 'OWNER';

-- 매장 60곳: 가격대, 카테고리, 예약금, 웨이팅 여부, 인기도를 정한다
CREATE TEMP TABLE st AS
SELECT n, lvl,
       CASE lvl WHEN 1 THEN (ARRAY['KOREAN', 'CHINESE', 'CAFE', 'KOREAN'])[1 + (r2 * 4)::int % 4]
                WHEN 2 THEN (ARRAY['JAPANESE', 'WESTERN', 'KOREAN', 'BAR'])[1 + (r2 * 4)::int % 4]
                ELSE (ARRAY['JAPANESE', 'WESTERN', 'KOREAN'])[1 + (r2 * 3)::int % 3] END AS category,
       (ARRAY['서울 강남구', '서울 마포구', '서울 성동구', '서울 종로구', '서울 용산구', '경기 성남시'])[1 + n % 6] AS district,
       CASE WHEN lvl = 3 THEN CASE WHEN r3 < 0.5 THEN 50000 ELSE 30000 END
            WHEN lvl = 2 AND r3 < 0.7 THEN CASE WHEN r4 < 0.5 THEN 10000 ELSE 20000 END
            WHEN lvl = 1 AND r3 < 0.25 THEN 5000 ELSE 0 END AS deposit,
       (ARRAY['FLEXIBLE', 'STANDARD', 'STRICT'])[1 + (r4 * 3)::int % 3] AS policy,
       CASE lvl WHEN 1 THEN r5 < 0.8 WHEN 2 THEN r5 < 0.5 ELSE r5 < 0.1 END AS waiting,
       CASE WHEN n IN (7, 23, 41, 55) THEN 0 ELSE 0.4 + r6 * 1.2 END AS pop,
       CASE WHEN n IN (12, 33) THEN 0.06 ELSE 0.005 END AS owner_cancel,
       n NOT IN (19, 48) AS has_menu
FROM (SELECT n, CASE WHEN r < 0.4 THEN 1 WHEN r < 0.8 THEN 2 ELSE 3 END AS lvl,
             random() AS r2, random() AS r3, random() AS r4, random() AS r5, random() AS r6
      FROM (SELECT n, random() AS r FROM generate_series(1, 60) n) a) b;

ALTER TABLE st ADD COLUMN name text, ADD COLUMN store_id bigint, ADD COLUMN owner_id bigint;
UPDATE st SET name = CASE
        WHEN category = 'KOREAN' AND lvl = 1 THEN (ARRAY['주꾸미 볶음', '돈까스 분식'])[1 + n % 2]
        WHEN category = 'KOREAN' AND lvl = 2 THEN '삼겹살 구이'
        WHEN category = 'KOREAN' THEN '한우 오마카세'
        WHEN category = 'JAPANESE' AND lvl = 2 THEN '라멘 하우스'
        WHEN category = 'JAPANESE' THEN '스시 오마카세'
        WHEN category = 'CHINESE' THEN '중식당'
        WHEN category = 'WESTERN' AND lvl = 2 THEN '파스타 키친'
        WHEN category = 'WESTERN' THEN '프렌치 다이닝'
        WHEN category = 'CAFE' THEN '브런치 카페'
        ELSE '와인바' END || ' ' || split_part(district, ' ', 2) || ' ' || n,
    owner_id = (SELECT id FROM own WHERE own.n = st.n);

INSERT INTO store (owner_id, name, category, address, waiting_available, reservation_duration_minutes,
                   reservation_slot_minutes, arrival_grace_minutes, deposit_enabled, deposit_amount, refund_policy,
                   created_at, updated_at)
SELECT owner_id, name, category, district || ' 시연로 ' || n, waiting, 90, 30, 10, deposit > 0, deposit,
       CASE WHEN deposit > 0 THEN policy END,
       ((SELECT first_day FROM cfg) - 60)::timestamp AT TIME ZONE 'Asia/Seoul', now()
FROM st;
UPDATE st SET store_id = s.id FROM store s WHERE s.name = st.name;

-- 메뉴: 가격대에 맞는 가격. 두 곳은 메뉴가 없어 미분류가 된다
INSERT INTO menu (store_id, name, price, description, created_at, updated_at)
SELECT st.store_id, split_part(st.name, ' ', 1) || ' 메뉴 ' || k,
       (CASE st.lvl WHEN 1 THEN 9000 + random() * 5000 WHEN 2 THEN 16000 + random() * 22000
                    ELSE 45000 + random() * 100000 END / 500)::int * 500,
       '시연 메뉴', now(), now()
FROM st, generate_series(1, 5) k
WHERE st.has_menu;

-- 테이블: 매장마다 8개
INSERT INTO store_table (store_id, table_number, capacity, min_capacity, status, created_at, updated_at)
SELECT st.store_id, k, (ARRAY[2, 2, 4, 4, 4, 4, 6, 6])[k], 1, 'ACTIVE', now(), now()
FROM st, generate_series(1, 8) k;

-- 예약 후보: 테이블, 날짜, 시간대마다 수요 확률로 뽑는다. 시간대는 2시간 간격이라 겹치지 않는다
CREATE TEMP TABLE r0 AS
SELECT st.store_id, st.owner_id, st.deposit, st.policy, st.owner_cancel, t.id AS table_id, t.capacity,
       -- 테이블 5번부터는 30분 늦게 시작해 시간대를 엇갈린다 (같은 테이블 안에서는 2시간 간격 유지)
       (d::date + sl.slot + CASE WHEN t.table_number > 4 THEN interval '30 minutes' ELSE interval '0' END)
           AT TIME ZONE 'Asia/Seoul' AS start_at,
       random() AS u_member, random() AS u_lead, random() AS u_hour, random() AS u_out, random() AS u_post,
       random() AS u_cancel_day, random() AS u_party, random() AS u_fail
FROM st
JOIN store_table t ON t.store_id = st.store_id
CROSS JOIN cfg
CROSS JOIN generate_series(cfg.first_day, cfg.today - 1, interval '1 day') d
CROSS JOIN (VALUES (time '11:30', 0.7), (time '13:30', 0.5), (time '17:30', 0.9), (time '19:30', 1.3)) sl(slot, w)
WHERE random() < 0.09 * st.pop * sl.w
      * CASE extract(isodow FROM d) WHEN 5 THEN 1.5 WHEN 6 THEN 1.5 WHEN 7 THEN 1.2 ELSE 0.8 END
      * CASE st.lvl WHEN 3 THEN 1.3 WHEN 2 THEN 1.0 ELSE 0.7 END
      * (0.8 + 0.4 * (d::date - cfg.first_day) / 180.0);

CREATE TEMP TABLE r1 AS
SELECT r0.*, c.id AS member_id,
       least(1 + (u_party * 4)::int, capacity) AS party,
       start_at - CASE WHEN u_lead < 0.25 THEN interval '1 hour' * (1 + u_hour * 5)
                       WHEN u_lead < 0.55 THEN interval '1 day' * (1 + (u_hour * 2)::int) + interval '3 hours'
                       WHEN u_lead < 0.85 THEN interval '1 day' * (3 + (u_hour * 3)::int) + interval '5 hours'
                       ELSE interval '1 day' * (7 + (u_hour * 13)::int) END AS created_at,
       CASE WHEN deposit > 0 THEN
                CASE WHEN u_out < 0.07 THEN 'EXPIRED_NOPAY' WHEN u_out < 0.105 THEN 'EXPIRED_CANCELED'
                     WHEN u_out < 0.13 THEN 'EXPIRED_FAILED' ELSE 'PAID' END
            ELSE 'CONFIRMED' END AS entry,
       -- 누적 구간: 고객 취소 → 점주 취소 → 노쇼 → 미처리 → 방문 완료
       CASE WHEN u_post < p.cancel THEN 'CUSTOMER_CANCEL'
            WHEN u_post < p.cancel + owner_cancel THEN 'OWNER_CANCEL'
            WHEN u_post < p.cancel + owner_cancel + p.no_show THEN 'NO_SHOW'
            WHEN u_post < p.cancel + owner_cancel + p.no_show + p.unprocessed THEN 'UNPROCESSED'
            ELSE 'COMPLETED' END AS outcome,
       CASE WHEN u_cancel_day < 0.2 THEN 0 WHEN u_cancel_day < 0.45 THEN 1 WHEN u_cancel_day < 0.65 THEN 2
            ELSE 3 + (u_cancel_day * 4)::int END AS cancel_days
FROM r0
-- 자주 오는 고객이 있도록 앞 번호 고객에 쏠리게 뽑는다
JOIN cust c ON c.n = 1 + (power(u_member, 2) * 19999)::int
CROSS JOIN LATERAL (SELECT
    CASE WHEN deposit = 0 THEN 0.10 WHEN policy = 'FLEXIBLE' THEN 0.12 WHEN policy = 'STANDARD' THEN 0.08 ELSE 0.05 END
        AS cancel,
    CASE WHEN deposit = 0 THEN 0.09 WHEN deposit <= 5000 THEN 0.05 WHEN deposit <= 10000 THEN 0.035
         WHEN deposit <= 20000 THEN 0.025 ELSE 0.015 END AS no_show,
    CASE WHEN deposit = 0 THEN 0.03 ELSE 0.012 END AS unprocessed) p;

-- 확정 후 결과는 결제가 끝난 예약과 예약금 없는 예약에만 적용한다
CREATE TEMP TABLE r2 AS
SELECT r1.*,
       CASE WHEN entry = 'PAID' OR entry = 'CONFIRMED' THEN created_at + interval '2 minutes' END AS confirmed_at,
       CASE WHEN entry NOT IN ('PAID', 'CONFIRMED') THEN NULL
            WHEN outcome IN ('CUSTOMER_CANCEL', 'OWNER_CANCEL')
                THEN least(greatest(created_at + interval '1 hour',
                                    start_at - interval '1 day' * cancel_days - interval '2 hours'),
                           start_at - interval '10 minutes')
            END AS cancelled_at
FROM r1;

INSERT INTO reservation (member_id, store_id, table_id, reservation_start_at, reservation_end_at, party_size, status,
                         requested_at, confirmed_at, cancelled_at, cancellation_reason, cancellation_actor,
                         checked_in_at, checked_in_by_member_id, completed_at, no_show_at, no_show_reason,
                         no_show_by_member_id, created_at, updated_at, hold_expires_at, deposit_amount_snapshot,
                         refund_policy_snapshot)
SELECT member_id, store_id, table_id, start_at, start_at + interval '90 minutes', party,
       CASE WHEN entry LIKE 'EXPIRED%' THEN 'EXPIRED'
            WHEN outcome IN ('CUSTOMER_CANCEL', 'OWNER_CANCEL') THEN 'CANCELLED'
            WHEN outcome = 'NO_SHOW' THEN 'NO_SHOW' WHEN outcome = 'UNPROCESSED' THEN 'CONFIRMED'
            ELSE 'COMPLETED' END,
       created_at, confirmed_at, cancelled_at,
       CASE WHEN cancelled_at IS NULL THEN NULL WHEN outcome = 'OWNER_CANCEL' THEN '매장 사정' ELSE '개인 사정' END,
       CASE WHEN cancelled_at IS NULL THEN NULL WHEN outcome = 'OWNER_CANCEL' THEN 'OWNER' ELSE 'CUSTOMER' END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'COMPLETED' THEN start_at + interval '1 minute' * (u_hour * 10) END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'COMPLETED' THEN owner_id END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'COMPLETED' THEN start_at + interval '90 minutes' END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'NO_SHOW' THEN start_at + interval '30 minutes' END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'NO_SHOW' THEN '연락 없음' END,
       CASE WHEN confirmed_at IS NOT NULL AND outcome = 'NO_SHOW' THEN owner_id END,
       created_at, now(),
       CASE WHEN deposit > 0 THEN created_at + interval '5 minutes' END,
       deposit, CASE WHEN deposit > 0 THEN policy END
FROM r2;

-- 예약금 결제: 예약당 최대 1건. 환불 비율은 환불 정책과 취소 시점으로 정한다
CREATE TEMP TABLE pay AS
SELECT r.id AS reservation_id, r.member_id, r.deposit_amount_snapshot AS amount, r.created_at, r.status AS r_status,
       r.cancelled_at, r.cancellation_actor, r1.entry, r1.u_fail,
       CASE WHEN r.cancellation_actor = 'OWNER' THEN 100
            WHEN r.cancellation_actor = 'CUSTOMER' THEN
                CASE r.refund_policy_snapshot
                    WHEN 'FLEXIBLE' THEN CASE WHEN d >= 1 THEN 100 ELSE 50 END
                    WHEN 'STANDARD' THEN CASE WHEN d >= 2 THEN 100 WHEN d = 1 THEN 50 ELSE 0 END
                    ELSE CASE WHEN d >= 3 THEN 100 WHEN d = 2 THEN 50 WHEN d = 1 THEN 20 ELSE 0 END END
            END AS refund_pct
FROM reservation r
JOIN r2 r1 ON r1.table_id = r.table_id AND r1.start_at = r.reservation_start_at
CROSS JOIN LATERAL (SELECT (r.reservation_start_at AT TIME ZONE 'Asia/Seoul')::date
                           - (r.cancelled_at AT TIME ZONE 'Asia/Seoul')::date AS d) dd
WHERE r.deposit_amount_snapshot > 0 AND r1.entry <> 'EXPIRED_NOPAY';

INSERT INTO payment (member_id, reservation_id, order_id, order_name, amount, payment_key, status, method,
                     approved_at, refunded_amount, failure_code, failure_message, created_at, updated_at)
SELECT member_id, reservation_id, 'demo-' || reservation_id, '예약금', amount,
       CASE WHEN entry = 'PAID' THEN 'demo_pk_' || reservation_id END,
       CASE WHEN entry = 'EXPIRED_CANCELED' THEN 'CANCELED' WHEN entry = 'EXPIRED_FAILED' THEN 'FAILED'
            WHEN refund_pct = 100 THEN 'REFUNDED' WHEN refund_pct > 0 THEN 'PARTIAL_REFUNDED' ELSE 'DONE' END,
       '카드',
       CASE WHEN entry = 'PAID' THEN created_at + interval '2 minutes' END,
       CASE WHEN refund_pct = 100 THEN amount WHEN refund_pct > 0 THEN amount * refund_pct / 100 ELSE 0 END,
       CASE WHEN entry = 'EXPIRED_FAILED' THEN (ARRAY['REJECT_CARD_COMPANY', 'EXCEED_MAX_DAILY_PAYMENT_COUNT',
                'INVALID_CARD_EXPIRATION', 'PROVIDER_ERROR', 'NOT_AVAILABLE_PAYMENT'])[1 + floor(u_fail * 5)::int] END,
       CASE WHEN entry = 'EXPIRED_FAILED' THEN '시연 결제 실패' END,
       created_at + interval '1 minute', now()
FROM pay;

INSERT INTO payment_refund (payment_id, idempotency_key, cancel_reason, refund_amount, status,
                            total_refunded_amount, requested_at, completed_at)
SELECT p.id, 'demo-refund-' || p.id, '예약 취소', p.refunded_amount,
       CASE WHEN p.refunded_amount > 0 THEN 'COMPLETED' ELSE 'NOT_REQUIRED' END, p.refunded_amount,
       pay.cancelled_at, CASE WHEN p.refunded_amount > 0 THEN pay.cancelled_at + interval '1 minute' END
FROM pay JOIN payment p ON p.reservation_id = pay.reservation_id
WHERE pay.cancelled_at IS NOT NULL AND p.status IN ('DONE', 'PARTIAL_REFUNDED', 'REFUNDED');

-- 최근 사흘 안의 환불 중 두 건은 첫 시도가 실패하고 재시도로 끝났다
INSERT INTO payment_refund (payment_id, idempotency_key, cancel_reason, refund_amount, status, failure_code,
                            failure_message, requested_at)
SELECT payment_id, 'demo-refund-failed-' || payment_id, '예약 취소', refund_amount, 'FAILED', 'PROVIDER_ERROR',
       '시연 환불 실패', requested_at - interval '30 seconds'
FROM payment_refund
WHERE status = 'COMPLETED' AND requested_at >= now() - interval '3 days'
ORDER BY requested_at DESC LIMIT 2;

-- 웨이팅: 웨이팅 매장에서 날마다 신청을 만든다
CREATE TEMP TABLE w0 AS
SELECT st.store_id, st.name AS store_name, d::date AS day,
       ((d::date + time '11:00') AT TIME ZONE 'Asia/Seoul') + interval '1 minute' * (random() * 540) AS created_at,
       random() AS u_member, random() AS u_wait, random() AS u_out, random() AS u_resp, random() AS u_late,
       random() AS u_noti, random() AS u_party
FROM st
CROSS JOIN cfg
CROSS JOIN generate_series(cfg.first_day, cfg.today - 1, interval '1 day') d
CROSS JOIN LATERAL generate_series(1, (random() * 2 * 6 * st.pop
        * CASE WHEN extract(isodow FROM d) >= 5 THEN 1.6 ELSE 0.8 END
        * (0.8 + 0.4 * (d::date - cfg.first_day) / 180.0))::int) k
WHERE st.waiting AND st.pop > 0;

CREATE TEMP TABLE w1 AS
SELECT w0.*, c.id AS member_id,
       row_number() OVER (PARTITION BY store_id, day ORDER BY created_at) AS num,
       4 + power(u_wait, 1.5) * 50 AS wait_min
FROM w0 JOIN cust c ON c.n = 1 + (power(u_member, 2) * 19999)::int;

CREATE TEMP TABLE w2 AS
SELECT w1.*,
       CASE WHEN (created_at AT TIME ZONE 'Asia/Seoul')::time > time '19:30' AND u_out < 0.35 THEN 'LEFT'
            -- 오래 기다릴수록 고객 취소가 가파르게 는다 (10분 4%, 30분 20%, 50분 52%)
            WHEN u_out < 0.02 + 0.0002 * wait_min * wait_min THEN 'CUSTOMER_CANCEL'
            WHEN u_out < 0.05 + 0.0002 * wait_min * wait_min THEN 'OWNER_CANCEL'
            WHEN u_out < 0.09 + 0.0002 * wait_min * wait_min THEN 'NO_RESPONSE'
            WHEN u_out < 0.12 + 0.0002 * wait_min * wait_min THEN 'AUTO_EXPIRED'
            WHEN u_out < 0.14 + 0.0002 * wait_min * wait_min THEN 'NO_SHOW'
            ELSE 'SEATED' END AS outcome
FROM w1;

INSERT INTO waiting (member_id, store_id, waiting_date, party_count, wait_number, status, created_at, updated_at,
                     end_reason, ended_at, called_at, call_expires_at, call_count, responded_at, arrival_intent,
                     entered_at, queue_order)
SELECT member_id, store_id, day, 1 + (u_party * 3)::int, num,
       CASE outcome WHEN 'SEATED' THEN 'SEATED'
                    WHEN 'CUSTOMER_CANCEL' THEN 'CANCELED' WHEN 'OWNER_CANCEL' THEN 'CANCELED' ELSE 'NO_SHOW' END,
       created_at, now(),
       CASE outcome WHEN 'CUSTOMER_CANCEL' THEN 'CUSTOMER_CANCELED' WHEN 'OWNER_CANCEL' THEN 'OWNER_CANCELED'
                    WHEN 'NO_RESPONSE' THEN 'NO_RESPONSE' WHEN 'AUTO_EXPIRED' THEN 'AUTO_EXPIRED'
                    WHEN 'NO_SHOW' THEN 'NO_SHOW' WHEN 'LEFT' THEN 'UNATTENDED_EXPIRED' END,
       CASE WHEN outcome IN ('CUSTOMER_CANCEL', 'OWNER_CANCEL')
                THEN created_at + interval '1 minute' * wait_min * (0.6 + u_resp * 0.35)
            WHEN outcome IN ('NO_RESPONSE', 'AUTO_EXPIRED', 'NO_SHOW')
                THEN created_at + interval '1 minute' * (wait_min + 10)
            -- 호출되지 않은 대기는 다음 날 06:00 일괄 정리
            WHEN outcome = 'LEFT' THEN ((day + 1) + time '06:00') AT TIME ZONE 'Asia/Seoul' END,
       CASE WHEN outcome IN ('SEATED', 'NO_RESPONSE', 'AUTO_EXPIRED', 'NO_SHOW')
                THEN created_at + interval '1 minute' * wait_min END,
       CASE WHEN outcome IN ('SEATED', 'NO_RESPONSE', 'AUTO_EXPIRED', 'NO_SHOW')
                THEN created_at + interval '1 minute' * (wait_min + 10) END,
       CASE WHEN outcome IN ('SEATED', 'NO_RESPONSE', 'AUTO_EXPIRED', 'NO_SHOW') THEN 1 ELSE 0 END,
       CASE WHEN outcome IN ('SEATED', 'NO_SHOW') THEN created_at + interval '1 minute' * (wait_min + 0.5 + u_resp * 4) END,
       CASE WHEN outcome IN ('SEATED', 'NO_SHOW') THEN 'COMING' END,
       CASE WHEN outcome = 'SEATED' THEN created_at + interval '1 minute' * (wait_min + 3 + u_late * 8) END,
       num
FROM w2;

-- 호출된 웨이팅의 첫 호출 이벤트, 고객 알림 작업, 알림톡
INSERT INTO waiting_event (event_key, waiting_id, event_type, occurred_at, call_count, recall_count, source_type,
                           source_id, details)
SELECT 'demo-called-' || id, id, 'CALLED', called_at, 1, 0, 'WAITING', id::text, '{}'::jsonb
FROM waiting WHERE called_at IS NOT NULL;

INSERT INTO notification_job (kind, job_key, member_id, store_id, waiting_date, event_type, target_id, call_count,
                              payload, status, result, attempt_count, recipients, sent_count, created_at,
                              started_at, finished_at)
SELECT 'NOTIFY', 'demo-call-' || w.id, w.member_id, w.store_id, w.waiting_date, 'WAITING_CALLED', w.id, 1,
       '{}'::jsonb, 'DONE', CASE WHEN r < 0.8 THEN 'SENT' WHEN r < 0.97 THEN 'NO_CONNECTION' ELSE 'SETTING_DISABLED' END,
       1, 1, CASE WHEN r < 0.8 THEN 1 ELSE 0 END, w.called_at, w.called_at, w.called_at + interval '1 second'
FROM waiting w, LATERAL (SELECT random() + w.id * 0 AS r) x
WHERE w.called_at IS NOT NULL;

INSERT INTO alimtalk_outbox (id, waiting_id, member_id, call_count, recall_count, transport_mode, recipient,
                             store_name, wait_number, expires_at, status, attempt_count, last_error_code,
                             next_attempt_at, created_at, updated_at)
SELECT gen_random_uuid(), w.id, w.member_id, 1, 0, 'solapi', '010-0000-0000', s.name, w.wait_number,
       w.call_expires_at, CASE WHEN x.r < 0.93 THEN 'SENT' ELSE 'FAILED' END, 1,
       CASE WHEN x.r >= 0.93 THEN 'NOT_KAKAO_USER' END, w.called_at, w.called_at, w.called_at + interval '5 seconds'
FROM waiting w JOIN store s ON s.id = w.store_id, LATERAL (SELECT random() + w.id * 0 AS r) x
WHERE w.called_at IS NOT NULL;

-- 오늘 최근 1시간: 운영 알림 패널용 결제와 알림톡
CREATE TEMP TABLE today_holds AS
SELECT st.store_id, st.deposit, st.policy, t.id AS table_id, c.id AS member_id,
       now() - interval '1 minute' * (random() * 55 + 2) AS created_at, random() AS u
FROM st JOIN store_table t ON t.store_id = st.store_id AND t.table_number <= 3
CROSS JOIN LATERAL (SELECT id FROM cust ORDER BY random() + t.id * 0 LIMIT 1) c
WHERE st.deposit > 0 AND st.pop > 0;

INSERT INTO reservation (member_id, store_id, table_id, reservation_start_at, reservation_end_at, party_size, status,
                         requested_at, confirmed_at, created_at, updated_at, hold_expires_at, deposit_amount_snapshot,
                         refund_policy_snapshot)
SELECT member_id, store_id, table_id, ((SELECT today FROM cfg) + time '21:30') AT TIME ZONE 'Asia/Seoul',
       ((SELECT today FROM cfg) + time '23:00') AT TIME ZONE 'Asia/Seoul', 2,
       CASE WHEN u < 0.92 THEN 'CONFIRMED' ELSE 'EXPIRED' END, created_at,
       CASE WHEN u < 0.92 THEN created_at + interval '2 minutes' END, created_at, now(),
       created_at + interval '5 minutes', deposit, policy
FROM today_holds;

INSERT INTO payment (member_id, reservation_id, order_id, order_name, amount, payment_key, status, method,
                     approved_at, failure_code, failure_message, created_at, updated_at)
SELECT r.member_id, r.id, 'demo-' || r.id, '예약금', r.deposit_amount_snapshot,
       CASE WHEN r.status = 'CONFIRMED' THEN 'demo_pk_' || r.id END,
       CASE WHEN r.status = 'CONFIRMED' THEN 'DONE' ELSE 'FAILED' END, '카드',
       r.confirmed_at, CASE WHEN r.status <> 'CONFIRMED' THEN 'REJECT_CARD_COMPANY' END,
       CASE WHEN r.status <> 'CONFIRMED' THEN '시연 결제 실패' END,
       r.created_at + interval '1 minute', now()
FROM reservation r
WHERE r.created_at >= now() - interval '1 hour' AND r.deposit_amount_snapshot > 0;

INSERT INTO alimtalk_outbox (id, waiting_id, member_id, call_count, recall_count, transport_mode, recipient,
                             store_name, wait_number, expires_at, status, attempt_count, last_error_code,
                             next_attempt_at, created_at, updated_at)
SELECT gen_random_uuid(), w.id, w.member_id, 2, 0, 'solapi', '010-0000-0000', 'demo', w.wait_number,
       now() + interval '10 minutes', CASE WHEN w.id % 13 = 0 THEN 'FAILED' ELSE 'SENT' END, 1, NULL,
       now(), now() - interval '1 minute' * (random() * 55), now() - interval '1 minute' * (random() * 50)
FROM waiting w
WHERE w.waiting_date = (SELECT today FROM cfg) - 1 AND w.called_at IS NOT NULL
LIMIT 40;

UPDATE waiting_sse_capacity SET retained_roots = 41250 WHERE id = 1;

-- 접속 기록: 예약과 웨이팅을 한 날은 반드시 접속이 있고, 그 밖에 둘러보기만 한 날을 더한다
INSERT INTO member_daily_visit (member_id, visit_date, first_seen_at)
SELECT member_id, (at AT TIME ZONE 'Asia/Seoul')::date, min(at)
FROM (SELECT member_id, created_at - interval '3 minutes' AS at FROM reservation
      UNION ALL SELECT member_id, created_at - interval '2 minutes' FROM waiting) a
GROUP BY 1, 2;

INSERT INTO member_daily_visit (member_id, visit_date, first_seen_at)
SELECT c.id, d::date, (d::date + time '09:00') AT TIME ZONE 'Asia/Seoul' + interval '1 minute' * (random() * 780)
FROM cust c CROSS JOIN cfg
CROSS JOIN generate_series(cfg.first_day, cfg.today - 1, interval '1 day') d
WHERE random() < c.act * 0.02 * (0.8 + 0.4 * (d::date - cfg.first_day) / 180.0)
      * CASE WHEN d::date >= cfg.today - 30 THEN 1.25 ELSE 1 END
ON CONFLICT DO NOTHING;

-- 검색 기록: 동의어 추가 전에는 '스파게티', '오마까세', '쭈꾸미'가 0건이었다
INSERT INTO store_search_log (keyword, filtered, result_count, searched_at)
SELECT kw, filtered,
       CASE WHEN kind = 'hit' THEN 1 + (r * 9)::int
            WHEN kind = 'fixable' AND d::date >= cfg.synonym_day THEN 2 + (r * 4)::int
            ELSE 0 END,
       (d::date + time '10:00') AT TIME ZONE 'Asia/Seoul' + interval '1 minute' * (r2 * 720)
FROM cfg
CROSS JOIN generate_series(cfg.first_day, cfg.today - 1, interval '1 day') d
CROSS JOIN LATERAL generate_series(1, (120 * (0.8 + 0.4 * (d::date - cfg.first_day) / 180.0))::int) k
CROSS JOIN LATERAL (SELECT random() + k * 0 AS u, random() + k * 0 AS r, random() + k * 0 AS r2,
                           random() + k * 0 < 0.25 AS filtered) x
CROSS JOIN LATERAL (SELECT CASE WHEN u < 0.09 THEN 'fixable' WHEN u < 0.13 THEN 'none' ELSE 'hit' END AS kind,
        CASE WHEN u < 0.09 THEN (ARRAY['스파게티', '오마까세', '쭈꾸미'])[1 + (u * 33.3)::int % 3]
             WHEN u < 0.13 THEN (ARRAY['쌀국수', '타코', '비건'])[1 + (u * 75)::int % 3]
             ELSE (ARRAY['스시', '파스타', '한우', '라멘', '브런치', '와인바', '중식당', '삼겹살', '돈까스',
                         '오마카세', '카페', '강남', '마포'])[1 + (u * 97)::int % 13] END AS kw) k2;

-- 결과 불명(TIMEOUT)을 거쳤다가 재확인으로 정리된 결제. 승인을 요청한 결제 90건 중 1건(약 1.1%)이다.
-- 앞의 난수 순서를 바꾸지 않도록 난수 대신 결제 ID로 고른다.
INSERT INTO payment_status_history (payment_id, previous_status, status, source, detail, created_at)
SELECT p.id, s.previous_status,
       CASE WHEN s.status = 'RESOLVED' THEN CASE WHEN p.status = 'FAILED' THEN 'FAILED' ELSE 'DONE' END ELSE s.status END,
       s.source, s.detail, p.created_at + s.after
FROM payment p
CROSS JOIN (VALUES ('READY', 'TIMEOUT', 'TOSS_CONFIRM', '시연 승인 응답 없음', interval '1 minute'),
                   ('TIMEOUT', 'RESOLVED', 'TOSS_QUERY', '시연 재확인으로 정리', interval '3 minutes'))
     AS s(previous_status, status, source, detail, after)
WHERE p.status IN ('DONE', 'PARTIAL_REFUNDED', 'REFUNDED', 'FAILED') AND p.id % 90 = 0;

COMMIT;

SELECT 'reservation' AS t, count(*) FROM reservation UNION ALL SELECT 'payment', count(*) FROM payment
UNION ALL SELECT 'waiting', count(*) FROM waiting UNION ALL SELECT 'member_daily_visit', count(*) FROM member_daily_visit
UNION ALL SELECT 'store_search_log', count(*) FROM store_search_log;
