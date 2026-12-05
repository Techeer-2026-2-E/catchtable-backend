# dev 통합 점검 (발표 전)

**결론: 합쳐진 `dev`는 빌드·스키마·배포 구성·핵심 흐름·장애 경로에서 동작이 깨진 곳이 없다. 고칠 것은 문서 2건이고, 발표 시연 전에 정해야 할 구성·데이터 공백이 3건 있다.**

**통과 37 · 실패 2(둘 다 문서) · 확인 못 함 6**

- 작업일: 2026-12-04 (22:53~23:20 KST)
- 기준: `test/dev-integration-check-20261204` = `origin/dev@3082311` (PR #323까지). 열려 있는 #324(웹 푸시)는 뺐다.
- 환경: macOS, Docker 29.10.1, Compose v5.8.1, JDK 21.0.12.1. 이 점검이 만든 로컬 컨테이너만 썼다. 운영·공용 DB, 실제 Toss·SOLAPI는 호출하지 않았다.
- 점검 중에는 제품 코드를 고치지 않았다. 점검 스크립트와 근거 파일(패널 조회 결과, 캡처)은 점검한 작업 트리의 `.ctcheck/`에만 있고 저장소에는 올리지 않았다. 수정은 아래 후속 절에 있다.

## 영역별 결과

### 1. 빌드·스키마

| 확인한 것 | 실제 명령·환경 | 결과 | 근거 |
| --- | --- | --- | --- |
| 빈 DB에 Flyway 전체 적용 | 격리 컨테이너 `postgres:16`(55433)에 새로 만든 `catchtable_test`, 그리고 배포 Compose의 빈 `catchtable` | 통과 | 두 곳 모두 61개 적용, 최신 `v56`, 실패 0 (`flyway_schema_history`, 앱 로그 `Successfully applied 61 migrations`) |
| 전체 빌드와 테스트 | `DB_HOST=localhost DB_PORT=55433 DB_NAME=catchtable_test DB_USERNAME=catchtable DB_PASSWORD=catchtable REDIS_HOST=localhost REDIS_PORT=56379 ./gradlew build` (`redis:7-alpine` 56379) | 통과 | `BUILD SUCCESSFUL in 1m 29s`. 137개 클래스 1306개 테스트, 실패·오류·건너뜀 0 (`build/test-results/test/*.xml` 합산) |
| CI의 두 번째 단계 | `python3 -m unittest discover -s tools/redis-product -p 'test_*.py'` | 통과 | 5개 OK |

### 2. 배포 구성 (`deploy/`)

`deploy/README.md` 순서 그대로 했다: `.env.example` 복사 → 값 채움(`COMPOSE_PROJECT_NAME=ctcheck`, `APP_IMAGE`, `APP_PORT=127.0.0.1:18080`, `COMPOSE_FILE`, `GRAFANA_ADMIN_PASSWORD`) → `docker compose config --quiet` → `docker compose up -d --build` → `grafana-reader.sql` → `GRAFANA_DB_PASSWORD` 넣고 Grafana 다시 띄움.

| 확인한 것 | 결과 | 근거 |
| --- | --- | --- |
| 문서 절차로 8개 서비스 기동 | 통과 | 앱·PostgreSQL·Redis·Prometheus·Grafana·수집기 3개 모두 Up. 앱 시작 3.5초 |
| 내부 health (8081) | 통과 | `docker compose exec -T prometheus wget -qO- http://app:8081/actuator/health` → `{"status":"UP"}` |
| 공개 health | 통과 | 모니터링 ON이면 공개 포트 `/actuator/health`·`/actuator/prometheus`는 404(문서와 같다). 모니터링 없이 띄우면 `{"status":"UP"}` |
| Prometheus 수집 | 통과 | 문서의 targets 명령 → 4개 모두 `"health":"up"` (첫 수집 전 15초 동안은 `unknown`) |
| 대시보드 등록 | 통과 | 시스템 5개 + 비즈니스 5개, 데이터소스 2개(`catchtable-prometheus`, `catchtable-business-db`=`grafana_reader`) |
| 시스템 대시보드 5개 패널 조회 | 통과 | 39개 패널 오류 0. 빈 패널은 아래 목록 |
| 비즈니스 대시보드 5개, 빈 DB | 통과 | 52개 패널 오류 0. 데이터가 없어 33개가 비어 있음(정상) |
| 비즈니스 대시보드 5개, 시연 데이터 | 통과 | 52개 중 50개에 값, 오류 0. 브라우저(Playwright)로 5개 화면을 열어 "No data"가 같은 2개뿐인 것도 확인. 캡처 `.ctcheck/out/demo-biz-*.jpeg` |
| 문서의 쿼리 검사 도구 | 통과 | `PSQL='docker exec -i <postgres> psql -U grafana_reader -d catchtable_demo' python3 scripts/business-metrics/check_dashboard_sql.py` → 실패 0건 |

패널 조회는 `.ctcheck/panels.py`로 Grafana API(`/api/ds/query`)에 대시보드의 쿼리를 그대로 보내 확인했다. 결과 원본은 `.ctcheck/out/panels-*.txt`.

**빈 패널 목록 (오류 패널은 없다)**

- 흐름을 돌린 뒤에도 비어 있던 시스템 패널: 서비스 지표의 `Cache Hit Ratio`, `Cache Bypass / Busy`, `Fallback Dispatch`, `PG Rejected / Deadline Exceeded`, `PG Latency p95/p99`. 해당 일이 일어난 뒤에는 그려졌다(캐시 조회 반복·Redis 중단 뒤 앞의 세 개 확인). 카운터가 처음 생긴 순간의 증가분은 `rate()`에 잡히지 않아, 요청이 이어져야 보인다. 문서에도 "한 번도 발생하지 않은 카운터는 비어 있을 수 있다"고 적혀 있다.
- 시연 데이터를 넣어도 비는 패널: 비즈니스 5의 `웨이팅 신청 API p95`, `429, 503 거절 수`. 둘 다 DB가 아니라 Prometheus 값이다. 문제 2 참고.

### 3. 핵심 흐름 (실제 HTTP, 합성 데이터)

배포 Compose 스택(앱 이미지 그대로)에 점검용 설정만 얹었다(`.ctcheck/compose.check.yml`): 가짜 PG 주소, 알림톡 모의 모드, 미호출 정리 cron, 검색 엔진 전환. 데이터는 `scripts/local-seed.sql`과 합성 회원·매장(SQL), 영업시간·웨이팅 접수·예약금은 점주 API로 넣었다.

| 흐름 | 결과 | 근거 |
| --- | --- | --- |
| 예약 (예약금 없음) | 통과 | 가능 시간 조회 200 → 선점 201(`PENDING_PAYMENT`, 남은 299초) → 해제 204 → 5분 뒤 다른 선점은 `EXPIRED`, 자리 복구 → 즉시 확정 201 → 고객 취소·점주 취소 200. 잔여 테이블 수 3→1 |
| 예약 (예약금 2만 원) | 통과 | 즉시 확정은 `409 RESERVATION_PAYMENT_REQUIRED` → 선점 → `prepare` 201 → 금액 틀리면 `409 PAYMENT_MISMATCH`, 남의 주문은 404 → `confirm` 200 `DONE` → 예약 `CONFIRMED` → 환불 예상 100% → 키 없이 취소는 `409 REFUND_NOT_COMPLETED` → `Idempotency-Key`와 취소 200, 결제 `REFUNDED`, 자리 복구. 가짜 PG 장부: 승인 1회, 취소 1회(재요청해도 늘지 않음) |
| 웨이팅 대기표 접수 | 통과 | 한산할 때 201(번호 바로 발급), 200명 동시 신청은 전부 202 `PENDING` + `Retry-After: 2` → 3초 뒤 전원 `REGISTERED`. 순번을 대조한 203건의 접수 순번과 식당 번호가 모두 같고, 전체 293건에 번호 중복 0. 같은 키 재전송 200, 키 없음 400, 같은 키 다른 인원 `409 WAITING_RECEIPT_KEY_CONFLICT`, 남의 대기표 404. `Location`·`Cache-Control: no-store` 확인 |
| 호출·응답·착석·노쇼·취소 | 통과 | 호출 200 → 고객 응답 → 착석 `SEATED` → 다른 팀 호출·재호출 → 노쇼 200(같은 요청 반복 200) → 호출 안 한 팀 노쇼는 `409 WAITING_NOT_TERMINABLE` → 대기표 취소 200 `CANCELED`, 착석한 팀의 대기표 취소는 409 `REJECTED`. 뒤 팀 순번 4→1 |
| 기존 경로 (장부 미전환 매장) | 통과 | 201 기존 응답, 같은 신청 200, 인원 다르면 `409 DUPLICATE_ACTIVE_WAITING`, 접수 닫힌 매장 `409 WAITING_CLOSED` |
| 06:00 미호출 정리와 `endReason` | 통과 | cron만 매분으로 바꿔 실제 스케줄러를 돌렸다. 접수일을 과거로 옮긴 `WAITING` → 다음 실행 뒤 상세·이용 내역 모두 `NO_SHOW` + `endReason: UNATTENDED_EXPIRED`, `active:false`. 지난 날짜의 `CALLED`와 오늘 `WAITING`은 그대로. 알림 작업·알림함 0건 추가. 고객 취소 `409 WAITING_NOT_CANCELLABLE`, 점주 노쇼 409. 06:00 시각 자체는 `WaitingExpirySchedulerTest.unattendedScheduleRunsAtSixInSeoul`(빌드에서 통과) |
| 알림 SSE | 통과 | 고객: `WAITING_CALLED`, `WAITING_POSITION_CHANGED`, `WAITING_EXPIRED`, `RESERVATION_CONFIRMED`, `RESERVATION_CANCELED`. 점주: `WAITING_CHANGED`. `docs/waiting-sse-durability.md` 표와 같다 |
| 알림함·안 읽음 | 통과 | 목록 200, `hasUnread:true` → 읽음 처리 204 → `false`. 알림 없는 회원 `false` |
| `notification_job` 처리 | 통과 | 69건 모두 `DONE`(`SENT` 54, 연결 없는 고객 `NO_CONNECTION` 15). 남은 작업 0 |
| 알림톡 (모의 모드) | 통과 | 호출마다 `alimtalk_outbox` `SENT`(`simulation-…`). 발송 전에 끝난 재호출은 `SKIPPED/CALL_INACTIVE` |
| 호출 알림 실패 표시 (#314) | 통과 | 발송 기록을 SQL로 `FAILED`로 바꾸니 점주 목록에 `callNoticeFailed:true`와 전화번호, 재호출 뒤 `false`·`null` |
| SSE 끊김 로그 (#318) | 통과 | 구독을 끊고 그 고객에게 알림을 보냄 → 앱 로그 ERROR·예외 0 |
| DB 검색 | 통과 | 이름 부분 일치, 0건 검색어 0건, 인원 조건, 2페이지 |
| OpenSearch 검색 | 통과 | 재색인 3건. "스파게티"→파스타 매장(동의어), "봉골레"(메뉴), "웨이팅"·"기존 식당"(nori). 점주가 메뉴를 추가하고 3초 뒤 "쭈꾸미"로 검색됨(Outbox) |
| OpenSearch 중단 시 DB 대체 | 통과 | 중단 중에도 200, DB 결과로 응답. 요청마다 약 1.0초 걸림(참고 2) |
| 접속·검색 기록 | 통과 | `member_daily_visit` 209행 = 요청한 고객 209명(점주는 없음), `store_search_log` 6행. 대시보드에 접속 고객 209, 검색 0건 비율 60%, 0건 검색어 3개로 반영 |

### 4. 장애 경로

| 확인한 것 | 결과 | 근거 |
| --- | --- | --- |
| Redis 중단 중 웨이팅 | 통과 | `docker compose stop redis` 뒤 3초 안에 health `DEGRADED`(HTTP 200). 중단 중 접수 201 3건, 60명 동시 신청 202 → 4초 뒤 60건 모두 번호 발급(60건 순번 일치), 기존 경로 201, 호출 200 |
| health 복귀 | 통과 | `docker compose start redis` 4초 뒤 `UP`. 복구 뒤 접수 201. 공개 포트(모니터링 없음)에서도 `DEGRADED`→`UP` |
| 예약 가능 조회 캐시 | 통과 | `AVAILABILITY_CACHE_ENABLED=true`. 1초 간격 조회 66번(23:05:49~23:06:58, 중단 전·중·후)이 모두 200(최대 0.17초). 중단 중 `availability_cache_bypass_total` 37 증가(DB로 계산). 앱 로그 ERROR 0 |

### 5. 문서·계약

| 확인한 것 | 결과 | 근거 |
| --- | --- | --- |
| 대기표 API (`docs/frontend/waiting-receipt-lifecycle.md`) | 통과 | 위 접수·조회·취소 응답과 상태 코드·헤더가 문서와 같다 |
| `endReason` (`feature-49`) | 통과 | 상세·이용 내역에 필드가 있고, 진행 중·예약 항목은 `null`. 값 `NO_SHOW`, `CUSTOMER_CANCELED`, `UNATTENDED_EXPIRED` 확인 |
| 점주 목록 (`feature-44`) | 통과 | `callNoticeFailed`, `customerPhone` 동작이 문서와 같다 |
| `deploy/README.md` 실행 절차 | 통과 | 순서·명령 그대로 동작. 작은 빠짐은 문제 5 |
| `README.md` 로컬 실행 | 통과 | 격리 DB에 `./gradlew bootRun` → health UP → `scripts/local-seed.sql`(두 번 실행해도 같음) → 예약 생성 201, 가능 시간·매장 목록 200 |
| `README.md` 예약금·환불 설명 | **실패** | 현재 동작과 다르다. 문제 4 |
| 키워드 검색 프런트 문서 | **실패** | `docs/frontend`에 없다. 문제 6 |

### 6. 시연 준비

| 확인한 것 | 결과 | 근거 |
| --- | --- | --- |
| 시연 데이터로 대시보드 재현 | 통과 | 아래 절차로 별도 스택(`catchtable_demo`)에서 재현. 시드 3초. 2분 간격으로 다시 조회해도 값이 같고, 앱이 시연 결제를 PG에 조회하지 않음(가짜 PG 호출 0) |

### 확인 못 함

| 항목 | 이유 |
| --- | --- |
| 알림톡 실패 → 문자 대체 발송을 실제 앱에서 | `solapi` 모드와 모의 SOLAPI 서버가 필요한데 만들지 않았다. 빌드의 `RestSolapiAlimtalkGatewayTest`(대체 발송 2개) 통과만 확인 |
| 대기표의 429 `WAITING_INTAKE_FULL`, 503, 취소 202, `WITHDRAWN` | 한도 초과·저장 장애·발급 중 취소를 HTTP로 만들지 않았다. 테스트로만 확인된 상태 |
| 루트 `docker compose up -d`를 문서 그대로 | 루트 Compose는 컨테이너 이름이 고정(`catchtable-postgres`)인데 이 PC에 건하의 기존 컨테이너가 같은 이름으로 있다. 건드리지 않으려고 `docker run`으로 같은 이미지를 띄웠다 |
| 공공데이터 CSV 적재와 `scripts/local-demo-seed.sql` | CSV 파일이 없다. 데모 시드는 CSV 없이 실행하면 "공공데이터 매장이 없습니다"로 멈추는 것만 확인 |
| Notion 정본(API·명세)과 대조 | 이 세션에서 Notion 연결이 인증되지 않았다 |
| EC2 실서버, 프런트 화면, GitHub CI 실행 | 로컬 점검 범위 밖. 실제 Toss·SOLAPI도 규칙에 따라 호출하지 않았다 |

## 발견한 문제

제품 동작이 틀린 것(버그)은 찾지 못했다. 아래는 시연·문서 쪽이다.

| # | 심각도 | 내용 | 재현 | 원인 추정 | 고칠 범위 추정 |
| --- | --- | --- | --- | --- | --- |
| 1 | 중간 (시연) | 배포 Compose 그대로면 알림톡과 OpenSearch 검색이 꺼져 있다. 발표에서 동의어 검색, 호출 알림톡·문자 대체를 배포 서버로 보여 줄 수 없다 | `deploy/docker-compose.yml`의 앱 환경변수에 `ALIMTALK_*`, `SOLAPI_*`, `SEARCH_ENGINE`, `OPENSEARCH_URL`이 없고 OpenSearch 서비스도 없다. 기본값은 `ALIMTALK_ENABLED=false`, `SEARCH_ENGINE=postgres`. 그 상태에서 "스파게티" 검색은 0건이었다. 같은 이미지에 설정을 얹으니 둘 다 동작했다 | 기능은 머지됐지만 배포 구성에는 반영하지 않음. 의도인지는 확인 못 함 | Compose에 환경변수 전달과 OpenSearch 서비스(선택) 추가, `deploy/README.md` 안내. 코드 변경 없음 |
| 2 | 중간 (시연) | 비즈니스 5의 `웨이팅 신청 API p95`, `429, 503 거절 수`는 시연 데이터를 넣어도 비어 있다 | 시연 스택에서 비즈니스 5를 연다 | Prometheus 값이라 실제 요청이 있어야 한다. 갓 띄운 스택은 30일 범위(간격 약 1시간)에서 점이 안 잡힌다. 범위를 15분으로 좁히니 p95는 그려졌다. 429·503은 실제 거절이 있어야 한다 | 시연 때 미리 웨이팅 신청을 보내고 범위를 좁혀 보거나, 이 두 패널은 설명으로 넘김. 결정 필요 |
| 3 | 낮음 (시연) | 시연 데이터에서 `결과 불명 비율`이 0%다 | 시연 스택의 비즈니스 2 | `seed_demo_data.sql`이 `payment_status_history`를 만들지 않는다. #309 기록의 1.1%는 이력 30건을 따로 넣고 본 값 | 시드에 이력 추가 |
| 4 | 낮음 (문서) | `README.md`의 예약금 설명이 지금 동작과 다르다 | README 75·79·87행: "prepare API는 없다", "실제 Toss 환불은 아직 호출하지 않는다", "양수 환불 실행 연결은 별도 보류". 실제로는 `POST /api/user/payments/prepare` 201, 취소 때 환불이 실행됨 | 초기 단계 설명이 남음 | 해당 문단 정리 또는 `docs/frontend/feature-10`·`feature-60` 링크로 교체 |
| 5 | 낮음 (문서) | 시연 데이터를 배포 Compose에 넣는 절차가 문서에 없다 | 시드는 이름에 demo가 있는 빈 DB에서만 돈다(스크립트의 검사). 그래서 `DB_NAME=catchtable_demo`로 처음부터 띄워야 하는데 `deploy/README.md`와 `docs/business-metrics.md`는 `psql -d catchtable_demo`만 적혀 있다. `deploy/.env.example`에 `GRAFANA_DB_PASSWORD` 줄도 없다 | #310에서 DB만 따로 붙여 확인함 | 아래 재현 절차를 문서에 옮김 |
| 6 | 낮음 (문서) | 키워드 검색(`keyword`)의 프런트 계약 문서가 없다 | `docs/frontend/feature-2-store-search.md` 표에 `keyword`가 없고 OpenSearch 대체 동작도 없다. `README.md`에만 있다 | #286·#305가 프런트 문서를 갱신하지 않음. Notion에 있는지는 확인 못 함 | 문서 한 절 추가 |

**참고 (고칠지는 판단 필요)**

1. 같은 시각 필드가 응답에 따라 `+09:00`과 `Z`(UTC)로 섞여 나온다. 방금 만든 값은 `+09:00`, DB에서 읽은 값은 `Z`다. 예: 호출 응답의 `calledAt`은 `…23:00:02+09:00`, 재호출 응답과 그 SSE는 `…14:00:02Z`. 같은 순간이라 날짜로 해석하면 문제없고 `feature-10` 문서에도 적혀 있다. 프런트가 문자열을 잘라 표시하는 곳이 있으면 9시간 어긋난다. 프런트 확인이 필요하다.
2. OpenSearch가 죽어 있으면 키워드 검색이 매번 약 1초(연결 제한 시간) 걸린 뒤 DB로 넘어간다. 한 번 실패하면 잠시 건너뛰는 장치는 없다.
3. SSE를 끊은 직후의 첫 알림은 `notification_job`에 `SENT`로 남았다. 서버가 끊김을 아직 모르는 구간이다. 문서도 "성공이 수신 증거는 아니다"라고 한다.

**실패처럼 보였지만 점검 쪽 문제였던 것**

- 미호출 정리 1·2차 시도 실패: 내 스크립트의 대기 루프 오류, 그리고 과거로 옮긴 데이터의 번호 충돌(`uk_waiting_store_date_number`). 데이터를 다시 만들어 3차에서 확인했다.
- 30일 범위에서 Prometheus 패널이 빈 것: 갓 띄운 스택이라 생긴 일이다(문제 2).
- bootRun을 끝낼 때 `pkill`과 `./gradlew --stop`을 썼다. 오늘 바뀐 Gradle 데몬 로그는 이 점검의 것 하나뿐이라 다른 작업에 영향은 없었다.

## 시연 재현 절차

이 순서로 대시보드 5개가 재현됐다. 시드는 실행 시각 기준 최근 180일과 최근 1시간을 만들므로 **발표 당일에 새 빈 DB로 다시 넣어야** 최근 구간이 비지 않는다(스크립트 설명에서 추정, 날짜를 넘겨 확인하지는 않았다).

**운영 중인 `deploy/.env`를 덮어쓰지 않도록 저장소를 다른 폴더에 받아 그 체크아웃에서 한다.** 같은 순서를 [배포 안내](../deploy/README.md#시연-데이터로-비즈니스-대시보드-보기)에도 옮겼다.

```bash
cd deploy                            # 별도 체크아웃의 deploy
cp .env.example .env
# .env에 넣을 값
#   DB_PASSWORD=<암호>
#   DB_NAME=catchtable_demo            # 이름에 demo가 있어야 시드가 돈다
#   COMPOSE_PROJECT_NAME=<고유 이름>    # 새 DB·지표 볼륨
#   APP_IMAGE=<앱 이미지 태그>
#   APP_PORT=127.0.0.1:18081
#   COMPOSE_FILE=docker-compose.yml:compose.monitoring.yml
#   GRAFANA_ADMIN_PASSWORD=<암호>
#   GRAFANA_DB_PASSWORD=<읽기 전용 암호>
#   GRAFANA_PORT=3001                  # 기존 스택과 겹치지 않게. 겹치면 Grafana가 뜨지 않는다
docker compose config --quiet
docker compose up -d --build
docker compose exec -T prometheus wget -qO- http://app:8081/actuator/health   # {"status":"UP"} 뒤에 진행
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < ../scripts/business-metrics/seed_demo_data.sql
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v reader_password="$1"' _ '<읽기 전용 암호>' < monitoring/grafana-reader.sql
```

- 화면: `http://localhost:<GRAFANA_PORT>/d/catchtable-biz-overview` (이어서 `-reservation`, `-waiting`, `-customer`, `-ops`), 계정 `admin`.
- 점검 때는 여기에 가짜 PG 주소와 알림톡 모의 모드를 더 얹었다(`.ctcheck/compose.check.yml`). 시연 결제를 PG에 조회하는 일은 없었으므로 대시보드 재현에는 필요 없다.
- 기술 대시보드의 캐시·PG 패널과 비즈니스 5의 Prometheus 패널은 요청이 이어져야 그려진다. 보여 줄 거라면 시연 전에 요청을 보내 두고 시간 범위를 좁힌다.
- 동의어 검색·알림톡 시연은 문제 1의 결정이 먼저다.

## 정리

`docker compose down -v`로 두 스택(`ctcheck`, `ctcheck-demo`)의 컨테이너·볼륨·네트워크를 지웠고, 테스트용 `ctcheck-test-pg`·`ctcheck-test-redis`와 빌드한 이미지 2개, 가짜 PG 프로세스, 암호가 든 `deploy/.env`도 지웠다. 지운 뒤 `ctcheck` 이름의 자원 0개, 쓰던 포트 모두 해제를 확인했다. 기존 `catchtable-postgres` 컨테이너와 볼륨은 그대로다. 내려받은 공개 이미지(수집기 3개, `eclipse-temurin:21-jdk`)는 캐시로 남아 있다.

## 결정이 필요한 것

1. 발표에서 동의어 검색과 알림톡을 배포 서버로 보여 줄지. 보여 준다면 배포 Compose에 설정을 넣어야 한다(문제 1).
2. 비즈니스 5의 Prometheus 패널 2개와 `결과 불명 비율`을 시연에서 어떻게 다룰지(문제 2·3).
3. README의 낡은 문단, 시연 절차, 키워드 검색 문서를 발표 전에 고칠지(문제 4·5·6).
4. 시각 표기가 섞이는 것을 프런트와 확인할지(참고 1).

## 후속: 문제 6건 수정 (2026-12-04)

건하 결정(2026-12-04): 발견한 문제는 모두 고친다. 배포 구성에서 Redis 기능도 쓴다. Notion 반영은 뒤로 미룬다. 위 점검 결과와 문제 목록은 당시 기록으로 그대로 둔다. Java 코드는 바꾸지 않았다.

| 문제 | 바꾼 것 |
| --- | --- |
| 1 | `deploy/docker-compose.yml`: 알림톡을 기본 모의 발송(`ALIMTALK_ENABLED=true`, `simulation`)으로 켜고 `SOLAPI_*`를 `.env`에서 받는다. 예약 가능 조회 캐시(`AVAILABILITY_CACHE_ENABLED`) 기본값을 켬으로 바꿨다. 새 파일 `deploy/compose.search.yml`: OpenSearch(nori)와 앱의 검색 설정. `COMPOSE_FILE`에 붙여서 켠다 |
| 2 | `business-5-ops.json`: Prometheus 패널 2개를 대시보드 기간과 관계없이 최근 6시간으로 그린다. 거절이 없으면 0을 그린다 |
| 3 | `seed_demo_data.sql`: 승인을 요청한 결제 90건 중 1건에 결과 불명 이력(`TIMEOUT` → 정리)을 넣는다. 앞의 난수 순서를 바꾸지 않도록 결제 ID로 고른다 |
| 4 | `README.md`: "prepare API는 없다", "환불은 아직 호출하지 않는다", "환불 실행은 보류"를 지금 동작과 연동 문서 링크로 바꿨다 |
| 5 | `deploy/README.md`: Redis·알림톡, 키워드 검색, 시연 데이터 넣는 순서를 추가. `deploy/.env.example`에 `GRAFANA_DB_PASSWORD`, 알림톡, 검색 예시 추가. `docs/business-metrics.md`, `docs/redis-product.md`에 바뀐 점 한 줄씩 |
| 6 | `docs/frontend/feature-2-store-search.md`: 키워드 검색 절 추가 |

### 검증

새 `.env.example`을 복사해 만든 격리 스택 두 개(`ctfix`, `ctfix-demo`)에서 확인하고 모두 지웠다.

| 확인한 것 | 방법 | 결과 |
| --- | --- | --- |
| Compose 구문 | `docker compose config --quiet` (기본만, 모니터링+검색 포함) | 통과 |
| 알림톡 기본값 | 추가 설정 없이 웨이팅 호출 | `alimtalk_outbox`에 `simulation`, `SENT` 1건 |
| 캐시 기본값 | 추가 설정 없이 예약 가능 시간 5번 조회 | `availability_cache_hit_total` 4, `compute` 1 |
| OpenSearch 구성 | `deploy/README.md`의 순서: 기동 → health → `SEARCH_REINDEX=true docker compose up -d app` | "매장 검색 재색인 완료". "스파게티"·"봉골레"로 파스타 매장이 나오고, 인원·카테고리 조건을 함께 줘도 맞게 걸러짐. 재색인 전에는 DB 결과로 응답. 다시 띄우면 재색인하지 않음 |
| 운영 알림 패널 | 웨이팅 신청 30건을 보낸 뒤 기본 범위(30일)로 조회, 브라우저로도 확인 | p95에 값, 거절 수는 0. 두 패널에 "Last 6 hours" 표시, "No data" 없음 |
| 시연 시드 | 새 `catchtable_demo`에 시드와 `grafana-reader.sql` 적용, `check_dashboard_sql.py` | 실패 0건. 결과 불명 비율 0% → 0.8%(최근 30일). 나머지 50개 패널 값은 수정 전과 같다 |
| 문서 | `git diff --check`, 대시보드 JSON 구문 | 통과 |

Java를 바꾸지 않아 `./gradlew build`는 다시 돌리지 않았다. CI와 EC2 실서버는 확인하지 않았다.

### 손대지 않은 것

- 시각 표기가 `+09:00`과 `Z`로 섞이는 것: 응답 계약이 바뀌는 일이라 프런트 확인 없이 바꾸지 않았다.
- OpenSearch 중단 중 검색이 매번 약 1초 걸리는 것: 동작을 새로 만드는 일이라 문서에만 적었다.
- 웨이팅 장부 접수(대기표)는 매장별로 SQL로 켠다. 서버에서 켤 매장은 정해지지 않았다.
- Notion 정본 반영(뒤로 미룸).

## 후속: 남은 확인 (2026-12-05)

건하 결정(2026-12-05): 배포를 뺀 나머지를 진행한다. 실서버(EC2) 반영과 리허설, 웨이팅 장부 접수를 켤 매장 선택은 하지 않았다.

| 확인한 것 | 방법 | 결과 |
| --- | --- | --- |
| 알림톡 실패 시 문자 대체 발송 (#313) | 빌드한 jar를 `ALIMTALK_MODE=solapi`, 발신번호 설정으로 띄우고 `SOLAPI_BASE_URL`을 루프백 모의 서버(`.ctcheck/mock_solapi.py`)로 돌렸다. 격리 `postgres:16`·`redis:7-alpine`, 가짜 키. 외부 발송 없음 | 호출 → 모의 서버가 받은 요청에 `from`(발신번호)과 `disableSms:false`, HMAC 인증 헤더 → 접수(`ACCEPTED`) → 약 35초 뒤 조회에서 "문자(SMS)로 전달됨"을 받아 `SENT`. 실제 SOLAPI와 휴대전화 수신은 확인하지 않았다 |
| 발송 결과를 알 수 없을 때 | 위 확인 중 모의 서버가 응답 없이 끊긴 첫 호출(점검 스크립트 오류) | `UNKNOWN`으로 남고 다시 보내지 않았다. 문서의 동작과 같다 |
| 프런트의 시각 처리 | 프런트 `dev@ac2aaea` 코드 읽기 | 날짜·시각은 모두 `dayjs`로 해석한다. 문자열을 자르는 곳은 영업시간(`HH:mm:ss`)뿐이다. `+09:00`과 `Z`가 섞여도 영향이 없다 |
| 프런트의 대기표·검색·호출 알림 실패 | 같은 코드 | 대기표 조회·재시도(`useWaitingReceipt`, `Retry-After`), `keyword` 전송, `callNoticeFailed` 표시가 있다 |
| 프런트의 `endReason` | 같은 코드 | **반영되지 않았다.** `WaitingEndReason`에 `UNATTENDED_EXPIRED`가 없고 화면은 `status`만 본다. 미호출 자동 정리 건도 "호출에 응답하지 않거나 제한시간 안에 입장하지 않아 순번이 만료됐어요"로 보인다(`WaitingPage.tsx`). 프런트 수정이 필요하다 |

프런트는 코드만 읽었고 화면을 실행하지 않았다.
