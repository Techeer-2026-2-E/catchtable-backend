# 가상 스레드 캐리어 고정으로 연결 풀이 멈춘 문제 (측정 w-all 1app-spread10s)

## 배경

D의 측정(Mac mini, feat/hardening e7eea40)에서 `w-all`(W1·W2 64·W3·N1 켬, 폭주 고객 20% SSE 구독), 앱 1대(Hikari 12), 1만 명/10초 조건 3회 중 2회(r2, r3)에 앱이 멈췄다.

- Hikari는 12개가 모두 빌려진 채(active=12, idle=0, waiting 101~105) 30초 대기 시간 초과를 반복했다. 같은 때 PostgreSQL의 `state='active'` 세션은 0이었다.
- 발급은 첫 묶음 2~4개(r2 384건, r3 231건) 뒤에 멈췄다. 접수 7,926건이 시간 초과로 실패했고, NOTIFY는 PENDING 350·PROCESSING 2로 남았다.
- 하트비트(`notification-heartbeat`), 결제 워커, 접수표 스케줄러(`waiting-receipt-1/2`), 접수 배처(`waiting-intake-writer-0`)도 연결을 얻지 못했다. `receipt-http-465` 같은 가상 요청 스레드에서 `알림 연결 등록 실패`가 찍혔다.
- 같은 JAR의 `w-off`(스위치 모두 끔, 같은 20% 구독) spread10s 3회, `w-all` open1s·limit에서는 나타나지 않았다.
- 스레드 덤프는 없다. 아래 원인은 코드와 로그로 좁힌 것이고 재현 테스트로 메커니즘을 확인한다.

## 원인

`waiting.intake.async.enabled=true`(배포 기본)이면 Tomcat 요청 스레드가 가상 스레드다(`ReceiptTransportConfiguration`, 이름 `receipt-http-`). 앱 이미지는 JDK 21이다. JDK 21에서는 가상 스레드가 `synchronized` 안에서 멈추거나(풀 연결 대기 포함) `synchronized` 진입을 기다리면 캐리어(기본 CPU 수, 측정 앱은 3개)를 놓지 않는다. 캐리어가 모두 이렇게 묶이면 연결을 쥔 다른 가상 스레드가 DB 응답을 받고도 다시 돌 캐리어가 없다. 그래서 연결을 돌려주지 못한다. DB는 할 일이 없으니 active 세션이 0이고, 앱은 12개를 다 빌려 준 상태로 멈춘다. 묶인 스레드가 30초 대기 끝에 포기하면 잠깐 풀리지만 같은 경로가 곧 다시 묶는다.

모니터 안에서 풀 연결을 기다리는 경로를 두 곳 찾았다.

1. **N1 구독 등록** (`NotificationService.subscribe`의 구독 준비 콜백 → `NotificationCluster.register`). 이 콜백은 `SseServletOutput.onWritePossible()`(synchronized)이 부른다. 컨테이너가 이것을 가상 요청 스레드에서 실행한다(로그의 `receipt-http-*`). N1을 켜면 그 안에서 `notification_connection` INSERT로 풀 연결을 기다린다. 구독자마다 모니터가 따로라 동시 구독 수만큼 캐리어가 묶일 수 있다.
2. **발급 reconcile** (`WaitingDispatch.reconcile`, synchronized). 300ms마다 모니터 안에서 `ledger.lanes()`로 DB를 읽는다. 발급 스케줄러(플랫폼 스레드)와 즉시 발급 요청(가상 요청 스레드, `afterCommit`)이 같이 부른다. 하나가 모니터 안에서 연결을 기다리면 뒤따르는 요청 스레드들이 모니터 진입에서 캐리어를 쥔 채 기다린다.

W1을 켰을 때만 보인 이유(추정): W1은 발급 TX에 알림함·작업 INSERT와 `pg_notify`를 더해 가상 요청 스레드가 연결을 오래 쥔다. NOTIFY 전송도 생겨 풀이 더 붐빈다. 1번 경로는 N1이 있어야 DB를 쓰고, `w-off`에는 N1이 없다. 2번 경로는 풀이 붐빌 때만 모니터 안 대기가 길어진다. open1s에서 안 나타난 것은 구독·접수·발급이 겹치는 시간이 짧아서로 보인다. 스레드 덤프가 나오면 두 경로 중 실제로 묶인 쪽을 확인한다.

Spring 콜백(`afterCommit`)에서 두 번째 연결을 얻는 경로도 확인했다. `NotificationJobProcessor.handOff`의 `afterCommit → registerIfConnected`는 같은 스레드에 아직 묶인 연결을 다시 쓰므로 두 번째 연결을 얻지 않는다. W1 묶음 기록 뒤 깨우기(`wakeAfterCommit`)와 `WaitingDispatch.afterCommit`은 DB를 쓰지 않거나 TX 밖에서 돈다. `REQUIRES_NEW`는 없다.

### origin/dev에도 있었나

- 1번은 N1이 만든 것이다. origin/dev의 구독 준비 콜백은 메모리 저장(`emitterRepository.save`)만 해서 모니터 안에서 DB를 기다리지 않는다.
- 2번은 origin/dev에도 같은 코드가 있다(`synchronized reconcile` + `ledger.lanes()`, 비동기 접수의 가상 요청 스레드). 풀이 붐비면 dev에서도 같은 방식으로 멈출 수 있는 잠재 문제다. 측정에서 스위치를 모두 끈 조건(w-off)으로는 아직 나타나지 않았다.

### 스레드 덤프로 확인 (2026-12-19, 3app-spread10s-r1)

D가 앱 3대(앱마다 CPU 1, 풀 4) 조건에서 멈춤을 다시 재현했다. 스레드 덤프와 `pg_stat_activity`를 남겼다(Mac mini `results/waiting/raw/h-e7eea40-w-all/3app-spread10s-r1/`).

- `pg_stat_activity`: 앱마다 연결 3~4개가 `idle in transaction`(wait `ClientRead`)으로 312~464초 열려 있었다. 마지막 쿼리는 대부분 접수표 조회(`SELECT r.*,w.wait_number,...queued_ahead`)였다. 그 밖에 `notification_job` 갱신·조회, JDBC 배열 타입 조회가 하나씩 있었다. DB는 결과를 보냈고 앱의 다음 명령을 기다렸다. 즉 연결을 쥔 스레드가 결과를 받고도 진행하지 못했다.
- 세 앱 모두 캐리어(`ForkJoinPool-1-worker-1/2`) 2개가 다 가상 스레드를 싣고 있었다. jstack은 가상 스레드 스택을 보여 주지 않는다.
- 앱 2·3: 발급 스케줄러 `waiting-receipt-2`(플랫폼)가 `WaitingDispatch.reconcile` 모니터를 쥔 채(`- locked ... WaitingDispatch`) `ReceiptWorkRepository.lanes`에서 Hikari 연결을 기다렸다. 같은 모니터는 즉시 발급 경로(`afterCommit`)의 가상 요청 스레드도 잡으므로, 그 스레드들은 모니터 진입에서 캐리어를 쥔 채 멈춘다. 원인 2와 맞다.
- 앱 1: 덤프 시점에 `WaitingDispatch` 모니터를 쥔 플랫폼 스레드는 없었다. 캐리어 2개를 무엇이 잡았는지는 jstack으로 보이지 않는다. 원인 1(구독 준비 콜백, 모니터 주인이 가상 스레드라 jstack에 안 보임)이거나 원인 2가 잠깐 풀린 순간일 수 있다.
- `WaitingIntakeLimit.refresh`도 모니터 안에서 연결을 기다렸다(앱 2·3). 하지만 이 모니터는 플랫폼 스케줄러만 잡으므로 캐리어를 묶지 않는다.
- 이 밖에 연결을 쥔 채 다른 것을 기다리는 플랫폼 스레드는 없었다. 하트비트·결제·메트릭·취소 정리는 모두 연결을 기다리는 쪽이었다. 다른 원인은 찾지 못했다.

## 변경

- `WaitingDispatch.reconcile`: `synchronized` 대신 `ReentrantLock`을 쓴다. 가상 스레드는 잠금 대기와 그 안의 풀 대기에서 캐리어를 놓는다. 한 번에 하나만 훑는 기존 동작은 그대로다. 스위치와 상관없는 기본 경로다.
- `NotificationCluster.registerSoon`(새 메서드): 구독 준비 콜백은 수신자를 표시만 하고, 하트비트 전용 플랫폼 스레드가 모아 한 문장(`unnest` upsert, 하트비트와 같은 SQL)으로 등록한다. 그 사이 끊긴 수신자는 건너뛴다. `NotificationService`가 이것을 부른다. 기존 `register`(동기)는 다른 호출부와 테스트용으로 남겼다.
  - 대가: 등록이 구독 직후가 아니라 하트비트 스레드가 돌 때(보통 수 ms, 풀이 붐비면 연결을 얻을 때까지) 된다. 그 사이 다른 앱에서 만든 이 회원의 NOTIFY는 기존처럼 "연결 없음"으로 끝날 수 있다. 등록 실패 때와 같은 범위다(다음 하트비트 5초 안에 다시 등록).
  - 구독자 수만큼 연결을 하나씩 쓰던 INSERT가 한 문장으로 묶여 풀 사용도 준다.
- 스위치는 새로 만들지 않았다. 2번은 기존 동작을 보존하는 버그 수정이고, 1번은 N1을 켰을 때만 동작한다.
- 알림 작업자 A의 `1aee366`(NOTIFY 레인 묶음 처리, `NotificationJobWorker`·`NotificationJobProcessor`·`NotificationJobRepository`)과 겹치는 파일은 없다.

## 재현 테스트

`VirtualThreadPoolStallTest` (테스트 DB, 테스트 안에서 최대 2개·대기 2초 Hikari 풀을 따로 만든다)

- 가상 스레드 2개가 TX로 연결 2개를 쥐고 `pg_sleep(0.3)` 하는 동안, 캐리어 수+2개의 가상 스레드가 대상 경로를 탄다. 쥔 쪽이 끝나는 시간이 1.5초 안이어야 한다.
- `dispatchReconcileDoesNotStallThePool`: `WaitingDispatch.tick()`(실제 `ReceiptWorkRepository`, Redis는 목).
- `subscriptionReadyDoesNotStallThePool`: 실제 `SseServletOutput.onWritePossible()`이 실제 `NotificationService` 구독 준비 콜백을 부른다(N1 켬). 등록 행이 모두 생기는지도 본다.
- 수정 전이면 묶인 스레드가 2초 풀 대기를 다 쓸 때까지 쥔 쪽이 끝나지 못해 실패해야 한다(발급 쪽은 `CannotGetJdbcConnectionException`도 난다).

## 검증

- 측정 장비 사용 제한(이 맥북에서 D의 Redis 장애 측정) 때문에 작성 시점에는 빌드·테스트를 돌리지 않았다. 아래는 빌드 허용 뒤(2026-12-19 03:45) 결과다.
- 대상 환경: 테스트 DB `catchtable_test_b`(localhost:55432), Redis localhost:56392.
- 수정 전(main 세 파일을 테스트 커밋 1fc6270 상태로 되돌림) `./gradlew test --tests com.catchtable.notification.job.VirtualThreadPoolStallTest`: 2개 모두 실패.
  - `dispatchReconcileDoesNotStallThePool`: `CannotGetJdbcConnectionException: Failed to obtain JDBC Connection`(연결 대기 2초 초과).
  - `subscriptionReadyDoesNotStallThePool`: 연결을 쥔 스레드가 끝나는 데 2.008초(기준 1.5초 미만).
- 수정 후 같은 명령: 2개 모두 통과(0.871초, 0.46초).
- 수정 후 `./gradlew build`: 성공. 테스트 1525개, 실패 0, 오류 0, 건너뜀 0.

## 남은 점

- 가상 스레드 스택까지 보려면 `jcmd <pid> Thread.dump_to_file -format=json <파일>`이 필요하다. jstack(`Thread.print`)은 캐리어만 보여 준다.
- 같은 조건(w-all 1app-spread10s) 재측정.
- 다른 `synchronized` 중 가상 스레드에서 오래 멈출 수 있는 곳: `ResponseBodyEmitter.send`(Spring 6.1, synchronized)와 `SseServletOutput` 쓰기 대기. 둘 다 DB 연결을 기다리지 않는다. `Object.wait`는 JDK 21이 캐리어를 보충한다. 이번에는 고치지 않았다.
