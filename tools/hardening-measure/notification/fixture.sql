-- 알림 측정 fixture. 매장 s(1~5)의 점주는 회원 s, 고객은 s*1000+1 ~ s*1000+500. 실제 개인정보 없음.
-- 매장 1: 대기 10명, 2: 100명, 3: 500명(모두 접속), 4: 100명(끊김·재접속 반복), 5: 100명(미접속)
BEGIN;
INSERT INTO member(id, name, phone, user_type) OVERRIDING SYSTEM VALUE
SELECT n, 'cth', '01000000000', 'OWNER' FROM generate_series(1, 5) n;
INSERT INTO member(id, name, phone, user_type) OVERRIDING SYSTEM VALUE
SELECT s*1000+i, 'cth', '01000000000', 'CUSTOMER' FROM generate_series(1, 5) s CROSS JOIN generate_series(1, 500) i;
SELECT setval(pg_get_serial_sequence('member','id'), 10000);

INSERT INTO store(id, owner_id, name, category, address, waiting_available,
                  reservation_duration_minutes, reservation_slot_minutes, arrival_grace_minutes)
OVERRIDING SYSTEM VALUE
SELECT s, s, 'cth-notify-' || s, 'KOREAN', 'fixture', true, 120, 30, 10 FROM generate_series(1, 5) s;
SELECT setval(pg_get_serial_sequence('store','id'), 100);

INSERT INTO store_table(store_id, table_number, capacity, status, min_capacity)
SELECT s, t, 4, 'ACTIVE', 1 FROM generate_series(1,5) s CROSS JOIN generate_series(1,8) t;
INSERT INTO business_hour(store_id, day_of_week, open_time, closing_time)
SELECT s, d, '00:00', '23:59' FROM generate_series(1,5) s CROSS JOIN generate_series(1,7) d;
ANALYZE;
COMMIT;
