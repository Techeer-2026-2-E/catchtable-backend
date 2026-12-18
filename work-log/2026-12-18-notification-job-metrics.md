# 알림 작업 지표 (고도화 N4)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 A. 알림 N4. 이슈·PR 없음(통합 PR "고도화"에서 연결)
- 기준 브랜치·커밋·환경: `origin/dev` `14efb12`, 작업 브랜치 `고도화-알림`, 격리 테스트 DB `catchtable_test_a`(포트 55432)·Redis 56391

## 배경과 목표

알림 전송 작업(`notification_job`)이 밀리는지, 연결이 없어 버려지는지, 생성부터 전송까지 얼마나 걸리는지 볼 지표가 없었다. 기존 알림 지표는 SSE 연결 열림 누계 `notification.sse.connections.ready` 하나다. 이후 N1~N3의 전후 측정에 쓸 기준 지표를 먼저 넣는다. 동작은 바꾸지 않으므로 설정 스위치는 두지 않는다.

## 판단과 근거

- **DB 적체 게이지는 5초 주기 캐시.** 스크레이프마다 DB를 세면 Prometheus 주기와 대상 수(앱 대수)만큼 쿼리가 늘어난다. 각 앱이 `@Scheduled(fixedDelay = 5000)`로 집계 쿼리 한 번을 돌려 결과를 메모리에 두고, 게이지는 그 값만 읽는다. 앱 1대당 5초에 쿼리 1건이다.
- **세는 범위는 미처리(PENDING·PROCESSING)만.** 두 상태는 기존 부분 인덱스(`idx_notification_job_pending`, `idx_notification_job_lease`)가 있고 건수가 작다. DONE·FAILED는 7일 보관분 전체를 읽어야 해서 주기 집계에서 뺐다. 끝난 작업의 상태·결과는 결과 카운터(`notification.job.results`)로 본다. FAILED는 `result="ATTEMPTS_EXCEEDED"`와 같다.
- **가장 오래된 나이는 스크레이프 시각에 계산.** 집계 때는 가장 오래된 `created_at`만 저장하고, 나이는 읽을 때 `Clock` 기준으로 계산한다. 그래서 적체가 계속되면 나이가 5초 계단 없이 늘어난다. 대신 마지막 집계 뒤 처리된 작업은 다음 집계(최대 5초)까지 남아 보인다. 집계에 실패하면 경고 로그를 남기고 이전 값을 유지한다.
- **결과·지연은 커밋 뒤 기록.** 결과 기록 TX(`NotificationJobProcessor`)가 커밋된 뒤에만 센다. 처리권을 잃은 시도(이전 attempt)의 기록과 롤백은 세지 않는다.
- **지연 히스토그램은 SENT만.** "생성 → 전송 완료"는 실제로 쓴 작업만 의미가 있다. 범위 1ms~2분으로 버킷 수를 제한했다(레인당 약 70개). REFRESH·QUEUE는 같은 매장의 변경이 한 작업으로 합쳐지고 최초 `created_at`을 유지하므로, 그 지연은 "합쳐진 변경 중 가장 오래된 것부터"의 시간이다.
- **레인 이름**은 워커의 전송 스레드 구분과 같다: `notify`(NOTIFY), `fanout`(REFRESH·QUEUE), `push`(PUSH).

## 실제 변경

- `notification/job/NotificationJobMetrics.java` 추가: 게이지 등록, 5초 주기 집계, 끝난 작업 기록.
- `NotificationJobProcessor`: 작업을 끝내는 네 곳(complete, completeFanout, claim 안의 merge·fail)에서 커밋 뒤 `metrics.finished(job)` 호출.
- `deploy/monitoring/grafana/dashboards/backend.json`: `Notification` 행과 패널 5개 추가. `deploy/README.md`에 한 줄 연결.

### 지표 목록 (측정 작업자 D용)

| Micrometer 이름 | Prometheus 이름 | 종류 | 태그 | 의미 | 앱 여러 대일 때 |
| --- | --- | --- | --- | --- | --- |
| `notification.job.oldest.age` | `notification_job_oldest_age_seconds` | 게이지(초) | `lane` | 레인별 가장 오래된 미처리(PENDING·PROCESSING) 작업의 생성 후 경과 시간. 없으면 0. 5초 주기 집계 | DB 값이라 같음 → `max` |
| `notification.job.open` | `notification_job_open` | 게이지 | `lane`, `status`(PENDING·PROCESSING) | 레인·상태별 미처리 작업 건수. 5초 주기 집계 | 같음 → `max` |
| `notification.job.results` | `notification_job_results_total` | 카운터 | `lane`, `result` | 끝난 작업 수. `result`는 `NotificationJobResult` 값 그대로: SENT, NO_CONNECTION, SETTING_DISABLED, STALE_CALL, MERGED, ATTEMPTS_EXCEEDED, NO_SUBSCRIPTION, PUSH_REJECTED. 한 번도 나오지 않은 값은 시계열이 없다 | 앱별 → `sum` |
| `notification.job.delivery` | `notification_job_delivery_seconds_{bucket,count,sum,max}` | 타이머(percentile histogram) | `lane` | SENT 작업의 `finished_at - created_at`. p95·p99는 `histogram_quantile` | 앱별 → `sum by (le)` |
| `notification.sse.connections.ready`(기존) | `notification_sse_connections_ready_total` | 카운터 | 없음 | 쓰기 준비가 끝나 등록된 SSE 연결 누계. 현재 연결 수가 아님 | 앱별 → `sum` |

주의:
- `SENT`는 연결에 쓰기를 마친 것이지 고객 수신 확인이 아니다(`NotificationJobResult` 주석과 같음). fanout은 대상 중 1명이라도 보내면 SENT다.
- `created_at`과 `finished_at`은 각각 기록한 앱의 `Clock`이다. 앱이 여러 대면 서버 시계 차이가 지연에 섞인다.
- "도입 전"(`origin/dev` `14efb12`)에는 이 지표가 없다. D가 같은 이름으로 전후를 비교하려면 N4가 들어간 JAR에서 "N1~N3 스위치 끔"을 "도입 전"으로 잰다.

### Grafana 패널 (`CatchTable 서비스 지표` → `Notification` 행)

| 제목 | 식 요약 |
| --- | --- |
| Oldest Unprocessed Job Age | `max by (lane) (notification_job_oldest_age_seconds)` |
| Open Jobs by Lane/Status | `max by (lane, status) (notification_job_open)` |
| Job Results | `sum by (lane, result) (rate(notification_job_results_total[…]))` |
| Job Create→Sent Latency p95/p99 | `histogram_quantile(0.95/0.99, sum by (le, lane) (rate(notification_job_delivery_seconds_bucket[…])))` |
| SSE Connections Opened | `sum(rate(notification_sse_connections_ready_total[…]))` |

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 전체 빌드·테스트 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_a … REDIS_PORT=56391 ./gradlew build` | 성공. 테스트 1417건, 실패 0, 건너뜀 0 (`build/test-results/test/*.xml` 집계) |
| 레인·상태별 건수, 가장 오래된 나이 | `NotificationJobMetricsTest.refreshCountsOpenJobsPerLaneAndAgesTheOldest` (테스트 TX 안에서 NOTIFY·QUEUE(PROCESSING)·PUSH 삽입 후 집계) | 건수 +1, 나이 = 고정 시계 − `created_at` |
| 결과별 카운터, SENT만 지연 기록 | `NotificationJobMetricsTest.finishedJobsAreCountedByResultAndSentOnesAreTimed` | SENT·NO_CONNECTION 각 1, 지연 1건 2초 |
| 커밋된 현재 시도만 셈 | `NotificationJobAttemptTest`에 카운터 증가량 검사 추가 (4종류 모두, ATTEMPTS_EXCEEDED 포함) | 처리권을 잃은 시도는 세지 않고 +1 |
| 실제 Prometheus 출력 이름·버킷 | 빌드한 JAR을 테스트 DB로 띄우고 `/actuator/prometheus` 확인. 구독 연결 1개 + 연결 없는 회원 작업 1개를 DB에 넣음. 확인 뒤 앱 종료·데이터 삭제 | 표의 이름 그대로 나옴. `notification_job_delivery_seconds_bucket` 78줄, `results_total{result="SENT"}`·`{result="NO_CONNECTION"}` 각 1 |
| 대시보드 JSON 구문 | `python3 -m json.tool deploy/monitoring/grafana/dashboards/backend.json` | 유효. Grafana에 실제로 띄워 보지는 않음(D의 측정 환경에서 확인) |

## 남은 점과 후속 작업

- Grafana 화면 표시는 미확인. D의 측정 환경에서 패널이 그려지는지 확인한다.
- 현재 SSE 연결 수 게이지는 없다(기존 지표는 열림 누계). N1에서 연결 등록 테이블이 생기면 그 행 수로 추가할 수 있다.
- N1 이후 앱별로 가져가는 작업이 달라져도 적체 게이지는 DB 전체 값이므로 의미는 같다.
