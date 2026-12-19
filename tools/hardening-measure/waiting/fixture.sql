-- 웨이팅 측정 fixture. 매장 1(폭주), 2(다른 매장), 3(예비). 점주 1~3, 고객 10001~40000. 실제 개인정보 없음.
BEGIN;
INSERT INTO member(id, name, phone, user_type) OVERRIDING SYSTEM VALUE
SELECT n, 'cth', '01000000000', 'OWNER' FROM generate_series(1, 3) n;
INSERT INTO member(id, name, phone, user_type) OVERRIDING SYSTEM VALUE
SELECT n, 'cth', '01000000000', 'CUSTOMER' FROM generate_series(10001, 40000) n;
SELECT setval(pg_get_serial_sequence('member','id'), 50000);

INSERT INTO store(id, owner_id, name, category, address, waiting_available,
                  reservation_duration_minutes, reservation_slot_minutes, arrival_grace_minutes)
OVERRIDING SYSTEM VALUE
SELECT s, s, 'cth-waiting-' || s, 'KOREAN', 'fixture', true, 120, 30, 10 FROM generate_series(1, 3) s;
SELECT setval(pg_get_serial_sequence('store','id'), 100);

INSERT INTO store_table(store_id, table_number, capacity, status, min_capacity)
SELECT s, t, 4, 'ACTIVE', 1 FROM generate_series(1,3) s CROSS JOIN generate_series(1,24) t;

INSERT INTO business_hour(store_id, day_of_week, open_time, closing_time)
SELECT s, d, '00:00', '23:59' FROM generate_series(1,3) s CROSS JOIN generate_series(1,7) d;
ANALYZE;
COMMIT;
