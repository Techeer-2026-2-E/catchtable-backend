# 앱 간 알림 전달 (고도화 N1)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 A. 알림 N1(결정 5, 6). 이슈·PR 없음(통합 PR "고도화"에서 연결)
- 기준 브랜치·커밋·환경: `고도화-알림` (N4 `39d683a` 위), 격리 테스트 DB `catchtable_test_a`(포트 55432)·Redis 56391

## 배경과 목표

SSE 연결은 각 앱의 메모리(`SseEmitterRepository`)에만 있다. 앱이 여러 대면 작업을 가져간 앱에 수신자 연결이 없을 때 재시도 없이 `DONE/NO_CONNECTION`으로 끝나, 연결된 손님도 알림을 못 받는다. 다른 앱을 깨우는 수단도 없었다(커밋 직후 `worker.wake`는 같은 앱만 깨운다).

목표: 각 앱이 자기에게 연결된 수신자의 작업만 가져가고, 어디에도 연결이 없으면 바로 `NO_CONNECTION`. 다른 앱은 PostgreSQL `LISTEN/NOTIFY`로 깨운다(Redis pub/sub은 쓰지 않음: Redis가 죽어도 알림은 가야 함). 스위치 `notification.cluster.enabled`(기본 false)로 끄면 기존과 같다.

## 판단과 근거

- **연결 등록 테이블 `notification_connection(member_id, instance_id, seen_at)`** (V58). 고객·점주 구독이 모두 `NotificationService.subscribe(memberId)`를 거치므로 수신자는 회원 id 하나로 충분하다.
- **앱 인스턴스 id**: 기동마다 `HOSTNAME(최대 40자)-UUID 앞 8자`. 컨테이너에서는 HOSTNAME이 컨테이너 id라 로그와 `pg_stat_activity`에서 앱을 알아볼 수 있다. 재시작하면 새 id가 되고, 이전 id의 행은 만료된다.
- **갱신 5초, 만료 15초(3배)**: 갱신을 두 번 연달아 놓쳐도(GC 멈춤, DB 순간 지연) 살아 있는 앱을 죽었다고 보지 않는다. 앱이 죽으면 그 앱에만 연결됐던 수신자의 작업은 최대 15초 기다렸다가 다른 앱이 `NO_CONNECTION`으로 끝낸다. 손님이 다른 앱으로 다시 연결하면(브라우저 재연결 수 초) 새 등록이 생겨 그 앱이 바로 가져간다. 60초 넘은 행은 아무 앱의 갱신이 지운다.
- **생존 판단은 DB 시각(`now()`)**: 앱마다 시계가 달라도 같은 판단을 하도록 `seen_at` 기록과 비교 모두 DB 시각으로 한다(작업의 lease 등 기존 시각은 그대로 앱 `Clock`).
- **등록 시점**: 구독 준비 콜백에서 메모리 저장 직후 바로 upsert한다. 5초 갱신만 쓰면 막 연결한 손님의 작업을 연결 없는 앱이 `NO_CONNECTION`으로 끝낼 수 있다. 끊길 때는 지우지 않는다. 끊긴 뒤 5초 안의 작업은 그 앱이 가져가 바로 `NO_CONNECTION`으로 끝내므로 결과가 같고, 다음 갱신이 행을 지운다. 갱신은 TX 하나에서 "지금 연결 목록 upsert → 이 앱의 더 오래된 행 삭제"라 등록과 겹쳐도 새 행을 지우지 않는다.
- **가져가기 조건 (`lockClaimableRouted`)**: 기존 `FOR UPDATE SKIP LOCKED`, lease 30초, 최대 3회, 회원·매장 순서 조건은 그대로 두고 수신자 위치 조건만 더했다. 스위치를 끄면 기존 쿼리(`lockClaimable`)를 그대로 쓴다.
  - NOTIFY: 수신자 연결이 이 앱에 있거나, 살아 있는 앱 어디에도 없을 때만 가져간다. 다른 앱에만 있으면 그 앱 몫이다.
  - REFRESH·QUEUE(fanout): 수신자가 여러 앱에 흩어진다(순번은 대기 손님 전체, 점주도 기기 여러 대). 원래 작업은 어느 앱이나 가져가고, 가져간 앱이 수신자 연결이 있는 **다른 앱마다 그 앱 몫의 작업**(`instance_id` 지정)을 만든 뒤 자기 연결에 보낸다. 앱 몫 작업은 그 앱만 가져가며(그 앱이 죽었으면 아무 앱이나), 순번은 그 앱이 보낼 때 다시 조회한다. 앱 몫 작업의 `created_at`은 원래 작업 시각이라 N4 지연 지표가 처음 변경부터 잰다. 합치기용 고유 인덱스는 원래 작업과 앱 몫을 나눴다.
  - 검토한 대안: fanout을 NOTIFY처럼 한 앱으로만 보내면 다른 앱의 손님이 순번을 못 받는다. 깨우기 신호에 순번 본문을 실어 보내는 방식은 신호를 놓치면 복구할 수 없어(안전망이 없음) 작업 행으로 남기는 쪽을 골랐다.
  - PUSH는 연결과 무관해 조건 없이 그대로다.
- **깨우기 신호**: 작업을 저장한 업무 TX 안에서 `pg_notify('notification_job', kind)`. 커밋될 때만 전달되고 롤백되면 버려지며, 같은 TX의 같은 신호는 PostgreSQL이 하나로 합친다. 앞의 앱 몫 작업도 같은 방식으로 신호를 보낸다. 받는 쪽(`NotificationJobListener`)은 Hikari 풀 밖의 전용 연결 1개로 `LISTEN`하고, 끊기면 1초 뒤 다시 연결한다. 다시 연결하면 놓쳤을 작업을 위해 레인을 한 번 깨운다. 조용히 끊긴 연결을 알아채려고 10초마다 `SELECT 1`을 보낸다. 신호를 놓쳐도 기존 1초 안전망이 처리한다.
- **PGConnection 사용을 위해 `build.gradle`의 PostgreSQL 드라이버를 `runtimeOnly` → `implementation`**으로 바꿨다(버전 변화 없음).

## 실제 변경

- `V58__create_notification_connection.sql`: 등록 테이블, `notification_job.instance_id`, fanout 합치기 인덱스 분리.
- `NotificationCluster`: 스위치, 인스턴스 id, 등록·5초 갱신, `pg_notify`, fanout 앱 몫 작업 만들기. 꺼져 있으면 모두 아무것도 하지 않는다.
- `NotificationJobListener`: LISTEN 전용 연결. 꺼져 있으면 시작하지 않는다.
- `NotificationJobProcessor`: 켜져 있으면 `lockClaimableRouted`. 합치기 확인은 같은 앱 몫끼리.
- `NotificationJobRecorder`: 켜져 있으면 저장 TX에서 신호(PUSH 제외).
- `NotificationJobSender`: REFRESH·QUEUE 원래 작업을 보낼 때 다른 앱 몫을 만든다.
- `NotificationService`: 구독 준비 때 등록. `SseEmitterRepository.memberIds()` 추가.
- `deploy/docker-compose.yml`: `NOTIFICATION_CLUSTER_ENABLED`(기본 false). `docs/waiting-sse-durability.md`에 한 줄 연결.

## N4 지표와 다중 앱

- 적체 게이지(`notification_job_oldest_age_seconds`, `notification_job_open`)는 DB 전체 값이라 앱마다 같다 → Grafana는 이미 `max`. 그대로 맞다.
- 결과·지연(`notification_job_results_total`, `notification_job_delivery_seconds`)은 앱별로 쌓이고 Prometheus 스크레이프 대상의 `instance` 라벨로 앱이 구분된다 → `sum`. 앱 인스턴스 태그는 따로 달지 않았다(재시작마다 id가 바뀌어 시계열만 늘어난다).
- 켜면 fanout 레인 결과에 앱 몫 작업도 1건씩 들어간다. 원래 작업의 결과는 그 앱이 직접 보낸 것만 반영한다(다른 앱 몫만 있으면 `NO_CONNECTION`). 손님 유실률은 notify 레인으로 본다.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 전체 빌드·테스트 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_a … REDIS_PORT=56391 ./gradlew build` | 성공. 테스트 1427건, 실패 0, 건너뜀 0 |
| 끈 상태 = 기존 | `NotificationClusterTest.switchedOffIgnoresConnectionsOnOtherApps`, `savedJobsSignalOtherAppsOnlyWhenSwitchedOn`(끈 쪽은 신호 없음), 기존 알림 테스트 전부 통과(기본값 false) | 등록·신호 없음, 다른 앱 연결과 무관하게 가져감 |
| A에 연결된 회원 작업은 A가 | `aJobForAMemberConnectedToAnotherAppIsLeftForThatApp`, `aJobSavedOnAppBIsSentByAppAOnTheWakeSignal`(B TX에서 저장+신호 → A의 LISTEN이 깨워 SENT, 안전망 없이) | 통과 |
| 아무 데도 연결 없으면 바로 NO_CONNECTION | `aMemberConnectedNowhereIsFinishedRightAwayAsNoConnection` | 통과 |
| 죽은 앱의 등록 만료 | `registrationsOfADeadAppExpire`(16초 지난 행 무시, 2분 지난 행 삭제), `heartbeatKeepsOnlyCurrentConnections` | 통과 |
| 신호를 놓쳐도 안전망 | `theSafetyNetDeliversWhenTheWakeSignalIsMissed`(신호 없이 저장, B 안전망은 손대지 않고 A 안전망이 SENT) | 통과 |
| fanout 앱 몫 | `fanoutIsForwardedToEveryOtherAppWithRecipients`(다른 앱 수만큼, 합쳐짐, 원래 시각 유지, 그 앱만 가져감) | 통과 |
| LISTEN 재연결 | `theListenerWakesTheWorkerAndReconnects`(`pg_terminate_backend`로 끊은 뒤 다시 신호 수신) | 통과 |
| 실제 JAR 2대 | 같은 테스트 DB로 포트 18180·18190, `NOTIFICATION_CLUSTER_ENABLED=true`. 회원 M은 18180, N은 18190에 구독. psql 한 TX에서 작업 저장 + `pg_notify`를 5회 | M 5건은 18180, N 5건은 18190이 SENT(앱별 `results_total`로 확인), 생성→완료 13~85ms. 연결 없는 회원은 NO_CONNECTION. 점주를 두 앱에 모두 구독시키고 REFRESH 3회 → 원래 작업 3건 + 다른 앱 몫 3건, 양쪽 스트림 모두 수신. `pg_stat_activity`에 `ct-listen-<id>` 2개. 확인 뒤 앱 종료·데이터 삭제 |

## 측정 작업자 D용

- 켜기: 앱 컨테이너 환경변수 `NOTIFICATION_CLUSTER_ENABLED=true`(모든 앱 같은 값). 끄면 "도입 전"(앱 메모리 연결만).
- 인스턴스 id: 기동마다 `HOSTNAME-8자`. 로그 `알림 앱 간 전달 켜짐 instanceId=...`.
- DB 연결: 켜면 앱마다 LISTEN 전용 연결 1개가 Hikari 풀(12) 밖에 더 생긴다. 앱 3대면 +3. `pg_stat_activity.application_name = 'ct-listen-<instanceId>'`.
- 볼 지표: `notification_job_results_total{lane="notify",result="NO_CONNECTION"}` 비율(유실), `notification_job_delivery_seconds`(생성→전송 p95·p99), `notification_job_oldest_age_seconds`. 앱 하나를 죽이면 그 앱 연결 손님의 작업은 재연결 전까지 최대 15초 적체로 보일 수 있다.

## 남은 점과 후속 작업

- 한 회원이 **여러 앱에 동시에** 연결된 경우(예: 휴대폰과 PC가 다른 앱) 고객 알림(NOTIFY)은 가져간 앱의 연결에만 간다. 점주 갱신·순번(fanout)은 모든 앱에 간다. NOTIFY까지 앱마다 나누면 결과·순서·N3의 단계 전달 판단이 복잡해져 이번에는 하지 않았다. 알림함에는 남는다.
- ~~손님이 연결을 옮긴 직후(이전 앱 행이 아직 살아 있는 5초 안) 작업은 이전 앱이 가져가 `NO_CONNECTION`일 수 있다. N2의 `Last-Event-ID` 재전송이 이 틈을 메운다.~~ 이 문장은 틀렸다. 2026-12-18 정정 아래 참고.
- Grafana 패널은 N4 그대로다(앱 대수 관계없이 의미 유지).

## 2026-12-18 정정: 독립 검토 반영 (H1, M1, M2, L7)

검토 보고서 `~/orca/experiments/catchtable-hardening/review/feat-hardening-829b074.md`.

### H1. V58 뒤 이전 JAR의 합치기 SQL 실패 → V58.1

- 문제: V58이 `uq_notification_job_refresh_pending`·`uq_notification_job_queue_pending` 조건에 `instance_id IS NULL`을 더했다. 이전 JAR(origin/dev)의 `ON CONFLICT (store_id) WHERE kind='REFRESH' AND status='PENDING'`은 이 조건을 함의하지 않아 인덱스를 고르지 못하고(42P10) 업무 TX 전체가 롤백된다. 롤백 배포·혼합 배포·"도입 전" 측정 DB 재사용에서 터진다.
- 고른 방법: 앱 몫 작업을 **별도 kind `REFRESH_APP`·`QUEUE_APP`**로 둔다. 같은 테이블·같은 lease·SKIP LOCKED·재시도 경로를 그대로 쓰면서 원래 kind의 부분 인덱스와 겹치지 않는다. 별도 테이블은 가져가기·lease·재시도를 다시 만들어야 해 코드가 커서 고르지 않았다. 이전 JAR는 `kind in (:kinds)`로 자기 kind만 가져가므로 새 kind 행을 읽지 않는다.
- `V58.1__restore_fanout_pending_indexes.sql`: kind CHECK에 두 kind 추가, 이미 있던 앱 몫 행을 새 kind로 옮김, `instance_id`는 새 kind에만 있도록 CHECK, 원래 두 인덱스를 V40.2 정의 그대로 다시 만들고 앱 몫용 인덱스 두 개(`uq_notification_job_refresh_app_pending`, `uq_notification_job_queue_app_pending`)를 따로 둔다. V58은 고쳐 쓰지 않았다.
- 순서 주의: V58.1은 V59~V62보다 번호가 작다. 이미 V62까지 적용된 DB는 `outOfOrder`가 꺼져 있어 기동 때 검증 실패("resolved migration not applied: 58.1")가 난다. 측정·통합 DB는 다시 만들거나 한 번만 `spring.flyway.out-of-order=true`로 적용한다. V58.1은 V59~V62와 순서 의존이 없어 어느 쪽이든 결과가 같다.
- 테스트: `NotificationLegacySqlTest`가 모든 마이그레이션을 적용한 DB에서 origin/dev의 `coalesceRefresh`·`coalesceQueue` 원문 SQL을 두 번씩 실행해 합쳐짐(PENDING 1건)을 확인한다. 같은 매장에 앱 몫 작업이 있어도 겹치지 않는다.

### M1. 연결을 옮긴 직후·죽은 연결의 `NO_CONNECTION`

- (a) emitter가 끝나거나 오류로 끊겨 이 앱에 그 회원 연결이 하나도 남지 않으면 연결 행을 바로 지운다(`NotificationCluster.disconnected`, 지운 사이 새로 연결됐으면 다시 등록). 테스트 `theRowGoesAwayWhenTheLastLocalConnectionCloses`.
- (b) cluster를 켰을 때 NOTIFY를 가져간 앱에 로컬 연결이 없는데(쓰기 대상이 없거나 모두 닫힘) 다른 살아 있는 앱에 행이 있으면, `NO_CONNECTION`으로 끝내지 않고 작업을 PENDING으로 되돌리고(`NotificationJobProcessor.handOff`) 자기 행을 지운 뒤 `pg_notify`로 다른 앱을 깨운다. 시도 횟수는 그대로 두어 앱 사이를 오가도 최대 3회에서 끝난다. 테스트 `anAppWithoutTheConnectionHandsTheJobToTheAppThatHasIt`.
- 한계(정정): **N2 재전송은 이 틈을 메우지 않는다.** 재전송은 구독할 때만 돈다. 회원이 이미 다시 연결한 뒤 생긴 작업을 이전 앱이 처리한 경우는 재전송 계기가 없다. (a)·(b)로 이 경우는 막았다. 남는 것은 **조용히 끊긴 연결**(모바일 네트워크 전환처럼 TCP가 알리지 않고 끊긴 경우)이다. 쓰기가 실패할 때까지 emitter가 남아 쓰기가 성공(`SENT`)으로 보이고, 행도 하트비트로 갱신된다. 이것은 N3(확인이 없으면 3초 뒤 웹 푸시)와, 다시 연결할 때의 N2 재전송으로만 보완된다.

### M2. 하트비트를 전용 스레드로

- 기본 스케줄러(스레드 1개)는 알림톡 동기 HTTP 발송 등과 같이 쓴다. 하트비트가 15초 넘게 밀리면 이 앱 회원이 "연결 없음"으로 보인다. `@Scheduled`를 빼고 `NotificationCluster.start()`가 만드는 전용 스레드 `notification-heartbeat`에서 5초마다 돈다(켜져 있을 때만). 예외는 모두 잡아 예약이 멈추지 않게 했다. 테스트 `heartbeatsRunOnTheirOwnThreadAndShutdownRemovesTheRows`.

### L7. 정상 종료 때 행 삭제

- `@PreDestroy`에서 이 앱의 행을 모두 지운다. 재시작한 앱 회원의 NOTIFY가 15초 만료를 기다리지 않고 "연결 없음"(N3면 즉시 푸시)이나 다시 연결한 앱으로 간다. 같은 테스트에서 확인.

## 2026-12-19 정정: 수정분 재검토 반영 (F3, F4, F5, F11)

- F3: 종료 때 하트비트 실행기를 멈춘 뒤 최대 1초 끝나기를 기다리고 행을 지운다. 진행 중인 갱신이 삭제 뒤에 행을 되살리지 않는다. 테스트 `heartbeatsRunOnTheirOwnThreadAndShutdownRemovesTheRows`(실행기 종료 확인).
- F4: 넘기기(`handOff`)가 자기 행을 지운 뒤, 커밋되면 이 앱에 그 회원 연결이 다시 있는지 보고 있으면 다시 등록한다(`disconnected`와 같은 방식). 테스트 `aHandOffKeepsTheRowOfAMemberWhoReconnectedMeanwhile`.
- F5: 넘기기 실패는 warn 로그를 남긴다. 넘겨받은 작업이 시도 횟수를 다 쓰면 `FAILED`(ATTEMPTS_EXCEEDED) 대신 `NO_CONNECTION`으로 끝낸다. 넘긴 작업은 "PENDING인데 시도 이력이 있음"으로 알아본다(보통 재시도는 PROCESSING의 lease 만료로 오고, PENDING으로 돌아가는 것은 넘기기뿐). 새 열(넘긴 횟수)을 두는 쪽보다 작고, 넘긴 작업은 보낼 연결을 찾지 못한 것이라 의미도 맞다. N3를 켜면 NO_CONNECTION이 바로 다음 단계(푸시)로 이어진다. 테스트 `aHandedOffJobThatRunsOutOfAttemptsEndsAsNoConnection`.
- F11: cluster를 끈 가져가기(`lockClaimable`)의 순서 조건에도 `REFRESH_APP`·`QUEUE_APP`을 넣었다. 테스트 `appShareJobsKeepTheirOrderWithTheSwitchOff`.
