-- 비즈니스 메트릭용 기록. 정의는 docs/business-metrics.md

-- 고객의 하루 첫 요청 (고객과 서울 날짜당 1행). 월간 접속자와 접속 → 예약 전환율에 쓴다
CREATE TABLE member_daily_visit (
    member_id     BIGINT      NOT NULL REFERENCES member (id) ON DELETE CASCADE,
    visit_date    DATE        NOT NULL,
    first_seen_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT pk_member_daily_visit PRIMARY KEY (member_id, visit_date)
);

CREATE INDEX idx_member_daily_visit_date ON member_daily_visit (visit_date);

-- 키워드 검색의 첫 페이지 결과 수. 검색 0건 비율과 0건 검색어에 쓴다
-- filtered: 카테고리, 인원, 날짜 조건이 함께 걸린 검색 (0건이어도 검색어 문제가 아닐 수 있다)
CREATE TABLE store_search_log (
    id           BIGSERIAL   PRIMARY KEY,
    keyword      TEXT        NOT NULL,
    filtered     BOOLEAN     NOT NULL,
    result_count INT         NOT NULL CHECK (result_count >= 0),
    searched_at  TIMESTAMPTZ NOT NULL
);

CREATE INDEX idx_store_search_log_searched_at ON store_search_log (searched_at);
