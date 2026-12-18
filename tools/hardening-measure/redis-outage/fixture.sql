-- 합성 fixture: 입점 매장 200곳, 매장당 테이블 8개, 매일 11:00-22:00 영업, 15분 슬롯(하루 41개), 이용 60분.
-- 예약 일부(매장·날짜마다 3건)를 넣어 수량 SQL이 실제 예약 행을 대조하게 한다. 실제 개인정보 없음.
BEGIN;
CREATE TEMP TABLE fx_owner AS
WITH ins AS (
  INSERT INTO member (email, password, name, phone, user_type)
  SELECT 'lt-owner-'||g||'@example.invalid','x','owner','010-0000-0000','OWNER' FROM generate_series(1,200) g
  RETURNING id)
SELECT id, row_number() OVER (ORDER BY id) AS n FROM ins;

CREATE TEMP TABLE fx_store AS
WITH ins AS (
  INSERT INTO store (owner_id,name,category,address,waiting_available,reservation_duration_minutes,
                     reservation_slot_minutes,arrival_grace_minutes,booking_open_days,booking_deadline_minutes)
  SELECT id,'lt-store-'||n,'KOREAN','Seoul',false,60,15,10,30,60 FROM fx_owner ORDER BY n
  RETURNING id)
SELECT id, row_number() OVER (ORDER BY id) AS n FROM ins;

INSERT INTO store_table (store_id,table_number,capacity,status)
SELECT s.id, t.no, t.cap, 'ACTIVE' FROM fx_store s
CROSS JOIN (VALUES (1,2),(2,2),(3,4),(4,4),(5,4),(6,6),(7,6),(8,8)) t(no,cap);

INSERT INTO business_hour (store_id,day_of_week,open_time,closing_time)
SELECT s.id, d, '11:00','22:00' FROM fx_store s CROSS JOIN generate_series(1,7) d;

INSERT INTO member (email,password,name,phone,user_type) VALUES ('lt-customer@example.invalid','x','customer','010-0000-0000','CUSTOMER');

INSERT INTO reservation (member_id,store_id,table_id,reservation_start_at,reservation_end_at,party_size,status,requested_at,confirmed_at)
SELECT (SELECT id FROM member WHERE email='lt-customer@example.invalid'), s.id, t.id,
       (((now() AT TIME ZONE 'Asia/Seoul')::date + d) + time '18:00')::timestamp AT TIME ZONE 'Asia/Seoul',
       (((now() AT TIME ZONE 'Asia/Seoul')::date + d) + time '19:00')::timestamp AT TIME ZONE 'Asia/Seoul',
       2, 'CONFIRMED', now(), now()
FROM fx_store s CROSS JOIN generate_series(0,30) d
JOIN store_table t ON t.store_id=s.id AND t.table_number IN (1,3,6);
-- 장애 중 쓰기(선점) 측정용 고객 2,000명
INSERT INTO member (email,password,name,phone,user_type)
SELECT 'cth-cust-'||g||'@example.invalid','x','customer','01000000000','CUSTOMER' FROM generate_series(1,2000) g;
COMMIT;
