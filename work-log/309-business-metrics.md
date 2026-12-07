# 비즈니스 메트릭 대시보드

- 작업일: 2026-12-01
- 관련 이슈와 PR: #309 (Grafana 구성 #306, 기술 지표 대시보드 #307)
- 기준 브랜치와 커밋, 환경: `feat/business-metrics` (`dev@96f5bff`), Java 21, 격리된 로컬 PostgreSQL 16과 Redis 7 컨테이너, Grafana 13.3.1

## 배경과 목표

기술 지표만 있어서 예약, 결제, 웨이팅, 고객과 관련된 운영 판단을 할 숫자가 없었다. 멘토 피드백("운영하며 내릴 결정을 먼저 떠올리고, 그 결정에 필요한 데이터를 보이게 하라")을 바탕으로 팀 4명이 낸 지표 후보를 합쳐 대시보드로 만들었다. 완료 조건은 지표마다 산식, 나쁨 기준, 먼저 확인할 것, 개선 방향을 정하고 로컬 Grafana에서 시연 데이터로 화면을 확인하는 것이다.

## 판단과 근거

- **지표 정의:** 팀 후보 중 정의가 엇갈린 8가지를 장단점을 비교해 정했다. 결과와 이유는 [비즈니스 메트릭](../docs/business-metrics.md#정한-기준과-이유-2026-12-01)에 있다. 코드에서 확인한 사실이 판단을 바꾼 경우가 셋 있다.
  - 노쇼는 점주가 직접 표시해서 미처리 예약이 남을 수 있다.
  - 웨이팅 자동 만료는 호출된 건만 끝내서 호출받지 못한 대기가 남는다.
  - 예약 하나에는 결제가 최대 1건만 생긴다.
- **수집 방식:** Grafana가 PostgreSQL을 SQL로 직접 조회한다. Prometheus 카운터는 과거 데이터와 예약 단위 분석(예약금별 노쇼 등)을 할 수 없고 집계 테이블과 배치는 지금 데이터 규모에 비해 무겁다.
- **새 데이터:** 접속 기록과 검색 기록만 새로 쌓는다. 접속은 백엔드가 고객의 하루 첫 요청을 남기는 방식으로 했다. 프런트 작업이 필요 없는 대신 비회원은 빠진다. 가격대는 컬럼 없이 메뉴 가격 중앙값으로 계산한다.
- **비교 기준:** 첫 화면은 "전월 대비" 대신 "선택한 기간과 직전 같은 길이 기간"을 비교한다. 달 중간에도 같은 일수끼리 비교되고 기간을 바꿔도 같은 쿼리를 쓴다.
- **접속 기록을 요청 경로에서 분리 (건하 결정, 2026-12-01):** 처음에는 요청 스레드에서 바로 INSERT했다. 개점 순간 1만 명의 그날 첫 요청이 웨이팅 신청이면 INSERT 1만 건이 Hikari 연결 12개를 함께 써서 접수 응답 p95(0.6초)를 늦출 수 있다. 그래서 크기 제한 큐와 쓰기 스레드 1개로 바꿨다. 큐가 가득 차면 요청은 그대로 두고 기록만 버린다. 통계 한두 건을 잃는 것보다 접수 지연이 더 비싸다고 봤다. 검색 기록은 웨이팅 접수 경로와 관계없어 그대로 두었다.
- **필터 등록:** 접속 기록 필터는 `@Component` 대신 `FilterRegistrationBean`으로 등록했다. `@Component` 필터는 `@WebMvcTest`가 함께 읽어서 기존 컨트롤러 슬라이스 테스트마다 기록기 빈이 필요해지기 때문이다.

## 실제 변경

- `V56__create_business_metric_logs.sql`: `member_daily_visit`(고객과 날짜당 1행), `store_search_log`(키워드 검색의 첫 페이지 결과 수와 조건 동반 여부).
- `metric/BusinessMetricRecorder`, `MemberVisitFilter`, `MetricFilterConfig`: `/api/user/` 요청의 `X-Member-Id`로 접속을 기록한다. 요청 스레드는 크기 제한 큐(1만 건)에 넣기만 하고, 쓰기 스레드 1개가 최대 500건씩 `batchUpdate`로 저장한다. 같은 서버는 그날 이미 넣은 고객을 기억해 큐에 한 번만 넣는다. 큐가 가득 차면 기록을 버리고 Micrometer 카운터 `business.metric.visits.dropped`를 올린다. 버리거나 쓰지 못한 고객은 다음 요청에서 다시 기록된다. 앱을 끌 때 큐에 남은 기록은 버린다. 점주와 없는 회원은 저장 SQL에서 걸러진다.
- `UserStoreController.searchStores`: 키워드 검색의 첫 페이지 응답 뒤에 검색 기록을 남긴다. 서비스 트랜잭션 밖이라 기록 실패가 검색 결과에 영향을 주지 않는다.
- `opensearch/synonyms.txt`: 파스타와 스파게티, 오마카세와 오마까세, 주꾸미와 쭈꾸미를 동의어로 추가했다(발표용 개선 사례).
- Grafana: PostgreSQL 데이터소스(`catchtable-business-db`), 대시보드 5개(패널 50개), 읽기 전용 계정 스크립트(`deploy/monitoring/grafana-reader.sql`), `compose.monitoring.yml`의 계정 환경변수.
- 도구: 대시보드 쿼리 검사(`scripts/business-metrics/check_dashboard_sql.py`), 시연 데이터(`scripts/business-metrics/seed_demo_data.sql`).
- 문서: `docs/business-metrics.md` 추가, `deploy/README.md`에 비즈니스 대시보드 설정 절차 추가.

## 검증

| 확인한 내용 | 실제 명령 또는 방법과 환경 | 결과와 근거 |
| --- | --- | --- |
| 접속과 검색 기록 | `./gradlew test --tests 'com.catchtable.metric.*'` (격리된 로컬 PostgreSQL `catchtable_test`, Redis) | 10개 통과. 쓰기 스레드가 큐를 비우면 저장, 기억하는 고객 수 상한, 같은 날 두 번 요청해도 1행, 큐가 가득 차도 요청 200과 버린 수 집계, 쓰기 실패 뒤 다음 요청에서 재기록, 점주와 잘못된 헤더와 점주 API는 미기록, 검색은 첫 페이지만 기록하고 조건 동반 표시 |
| 동의어 개선 | `StoreOpenSearchKeywordSearchTest` (Testcontainers OpenSearch, nori 포함) | 스파게티, 오마까세, 쭈꾸미로 해당 매장이 검색된다. 기존 14개를 포함해 15개 통과 |
| 전체 빌드 | `DB_HOST=localhost DB_PORT=5544 DB_NAME=catchtable_test DB_USERNAME=catchtable DB_PASSWORD=catchtable REDIS_HOST=localhost REDIS_PORT=6390 ./gradlew build` (이 작업 전용 PostgreSQL 16, Redis 7 컨테이너) | 성공, 테스트 1,291개 실패 0 (리뷰 반영 후 다시 실행) |
| 대시보드 쿼리 | `check_dashboard_sql.py`를 `grafana_reader` 계정으로 빈 스키마와 시연 DB에서 실행 | 쿼리 47개 모두 성공. 가장 느린 쿼리 130ms. 처음에는 퍼널 쿼리가 0.85초여서 결제 조인 방식을 바꿨다 |
| 읽기 전용 권한 | 같은 검사를 `grafana_reader`로 실행 | 처음에 퍼널 쿼리가 허용하지 않은 열까지 읽어 권한 오류가 났고 필요한 열만 읽도록 고쳤다 |
| 화면 | 로컬 Grafana 13.3.1에 시연 DB를 연결해 5개 대시보드를 Playwright로 캡처 | 모든 패널이 표시됨. Prometheus 패널 2개는 로컬에 Prometheus가 없어 비어 있음 |
| 배포 구성 | `docker compose -f docker-compose.yml -f compose.monitoring.yml config` | 계정 환경변수가 기본값으로 채워짐 |

CI, 실제 배포 서버, 프런트 연동은 확인하지 않았다. 시연 데이터의 수치(검색 0건 비율 감소 폭 등)는 시연용으로 정한 값이고 실측이 아니다.

## PR 리뷰 반영 (2026-12-01, #310)

CodeRabbit 리뷰 11건 중 9건을 고쳤다.

- 기억하는 고객 표시(`recordedDates`)에 상한(10만 명)과 날짜 교체를 두었다. 헤더에 아무 숫자나 보내면 메모리가 계속 커질 수 있었다(Major).
- 첫 화면 노쇼율은 예약금 유무를 합친 값이라 색으로 판정하지 않는다.
- 월별, 주별 추이는 온전한 달과 주부터 그린다.
- 재예약은 확정 예약만 센다.
- 휴면 고객은 수가 아니라 증가율에 기준 색을 적용한다.
- 429, 503 패널은 `/api/user/`만 센다.
- 데이터소스 암호는 `$GRAFANA_DB_PASSWORD` 형식으로 바꿨다. 중괄호 형식은 암호 안의 `$`를 다시 풀어서 깨진다.
- 시연 데이터의 실패 코드 배열 인덱스를 고쳤다.

남긴 2건은 지표 정의를 바꾸는 일이라 다음 작업으로 둔다. 결과 불명을 건수 대신 승인 요청 대비 비율로 보이는 것과, 진행 중인 웨이팅을 기다린 시간 구간의 분모에 넣는 것이다.

## 후속 반영 (2026-12-01, 건하 결정 4건)

#310이 먼저 dev에 머지되어 `fix/309-business-metrics-followup` 브랜치로 반영했다.

1. **결과 불명:** 건수 대신 "결과 불명 비율" 패널(승인 요청 중 `TIMEOUT`을 한 번이라도 거친 비율, 나쁨 1% 초과)로 바꿨다. 재확인 작업이 나중에 승인이나 실패로 바꾸므로 현재 상태가 아니라 `payment_status_history`로 센다. 읽기 전용 계정에 이 테이블의 `payment_id`, `status` 읽기 권한을 더했다. 실패 사유 막대에서는 결과 불명을 뺐다. 실패가 아닌 것을 실패 구성 막대에 두면 건수와 비율 기준이 섞여 헷갈린다.
2. **진행 중 웨이팅을 기다린 시간 구간 분모에 넣는 것:** 바꾸지 않았다. 근거("지난 날짜에는 자동 만료로 진행 중 웨이팅이 거의 없다")를 코드로 확인했는데 맞지 않았다. 자동 만료(`WaitingExpiryScheduler`, `Waiting.expire`)는 호출된 뒤 기한이 지난 `CALLED`, `CONFIRMED`만 끝낸다. 한 번도 호출되지 않은 `WAITING`은 점주가 취소하지 않으면 날짜가 지나도 남는다. 접수 마감(`closeWaiting`)도 매장의 접수 가능 여부만 바꾼다. 이 건은 지금 분모에서 빠진다. 근거를 문서에 적거나 리뷰에 답하지 않고 결정을 다시 받는다.
3. **운영 알림:** 이번에는 패널만 둔다. 규칙과 받을 채널은 배포 뒤 실제 데이터가 쌓이면 정한다.
4. **팀 확인 3건:** 답을 기다리지 않고 지금 정의로 반영했다. 답에 따라 바뀌는 것은 후속 작업이다.

검증

| 확인한 내용 | 방법과 환경 | 결과 |
| --- | --- | --- |
| 전체 빌드 | `DB_HOST=localhost DB_PORT=5546 DB_NAME=catchtable_test DB_USERNAME=catchtable DB_PASSWORD=catchtable REDIS_HOST=localhost REDIS_PORT=6392 ./gradlew build` (이 작업 전용 PostgreSQL 16, Redis 7 컨테이너) | 성공, 테스트 1,299개 실패 0 |
| 대시보드 쿼리 | `check_dashboard_sql.py`를 `grafana_reader`로 시연 DB에서 실행. 결과 불명 이력 30건을 넣어 확인 | 48개 모두 성공, 결과 불명 비율 1.1% |

## 남은 점과 후속 작업

- 나쁨 기준은 초안이다. 실데이터가 4주 이상 쌓이면 다시 정한다.
- 운영 알림은 패널로만 두었다. Grafana 알림 규칙과 받을 채널은 팀에서 정해야 한다.
- 팀 확인이 필요한 항목은 [확인할 것](../docs/business-metrics.md#확인할-것)에 적었다.
- 예약 가능 시간 조회 기록(퍼널의 조회 단계)은 조회 API 쓰기 부하를 검토한 뒤 다음 단계로 다룬다.
- 접속 기록의 메모리 캐시는 서버마다 회원 수만큼 커진다. 회원이 수십만을 넘으면 크기 제한 캐시로 바꾼다.
