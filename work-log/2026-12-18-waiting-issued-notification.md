# 웨이팅 번호 발급 알림 (고도화 W1)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 W1(결정 11). 프런트 계약 `~/orca/experiments/catchtable-hardening/contracts/waiting.md`(저장소 밖, 총괄 승인). 이슈·PR 없음(로컬 커밋까지).
- 기준 브랜치·커밋·환경: 작업 트리 `고도화-웨이팅`, `feat/hardening`(b3d6898: W2·W3·N4·N1·R1) 위. 로컬 PostgreSQL 테스트 DB `catchtable_test_b`(포트 55432, V58 때문에 다시 만듦), Redis 56392.

## 배경과 목표

대기표(202)를 받은 고객은 번호가 발급돼도 알림이 없어 `Retry-After` 간격으로 대기표를 다시 조회해야 했다. 발급 시점과 고객이 번호를 아는 시점 사이에 폴링 간격만큼 지연이 생긴다.

목표: 워커가 번호를 발급하면 같은 트랜잭션에 고객 알림을 기록하고 커밋 후 SSE·알림함·웹 푸시로 전달한다. 즉시 발급(201)은 제외. W2 묶음 발급·대체 경로에서도 건별로 정확히 한 번. 재조회는 안전망으로 유지. 스위치 기본값은 꺼짐.

## 판단과 근거

- **새 고객 알림 종류 `WAITING_REGISTERED`.** 대기표 조회의 `status: "REGISTERED"`, 웨이팅 이력의 `REGISTERED`와 이름을 맞췄다. 고객이 기다리는 결과이므로 알림함 저장·N2 재전송·N3 확인 대상인 고객 알림으로 두고, 수신 설정으로 끌 수 없는 필수 알림, 웹 푸시 대상, 알림톡 제외로 정했다. 계약 문서 2·3절.
- **본문 `payload`에 `receiptId`.** 대기표 화면은 대기표 id만 알고 있으므로 자기 알림인지 이 값으로 판단한다. `targetId`는 다른 웨이팅 알림과 같이 웨이팅 id.
- **즉시 발급 제외 방법.** 즉시 발급은 `WaitingDispatch.afterCommit` → `claim(lane, receiptId)`(대상 지정 단건) 경로이고, 워커는 `claimPrefix(lane, null, quantum)`이다. `Claim`에 `queued = (only == null)`을 실어 워커 경로만 알린다. 즉시 발급이 실패해 워커가 나중에 발급하면 그때 알린다(고객은 202를 받았으므로 맞다).
- **정확히 한 번.** 알림은 `ReceiptRegistration.complete`의 발급 트랜잭션 안에서 기록된다. 묶음이 실패해 롤백되면 알림도 없고, 한 건씩 대체 경로는 각 건의 트랜잭션에서 다시 기록한다. 같은 대기표는 한 번만 `REGISTERED`가 되고, 키도 `waiting-receipt:{receiptId}`로 고정해 알림함 `(member_id,event_key)`, 작업 `job_key` 유일 제약이 한 번 더 막는다.
- **묶음 기록.** 발급된 행 전체를 `CustomerNotificationBatch` 이벤트 하나로 발행하고, `NotificationJobRecorder.record(CustomerNotificationBatch)`가 알림함·NOTIFY·PUSH를 각각 `unnest` INSERT 한 문장으로 쓴다(`NotificationBatchRepository`). 키·본문·푸시 대상·설정 규칙은 건별 `record(CustomerNotificationEvent)`와 같은 함수를 쓴다. 발급이 1건이어도 같은 경로다.
- **N2와 합칠 지점(총괄 요청).** 묶음 경로는 알림함을 먼저 저장하고 `RETURNING event_key, id`로 알림함 id를 받아 둔다(`inboxIds`). N2가 eventId를 알림함 id로 바꾸면 `NotificationJobRecorder.record(CustomerNotificationBatch)`의 `// N2 연결 지점` 줄에서 그 id를 `payloadOf`에 넘기면 된다. 지금은 건별 경로와 같이 UUID eventId다. `ON CONFLICT DO NOTHING ... RETURNING`은 이미 있던 행의 id를 돌려주지 않는데, 이 경로에서는 대기표 키가 한 번만 쓰이므로 생기지 않는다.
- 알림톡 리스너(`AlimtalkOutboxListener`)는 건별 이벤트만 본다. 그래서 묶음 이벤트는 호출(`WAITING_CALLED`)과 알림함 대상이 아닌 종류를 생성 시점에 거부한다.

## 실제 변경

- `V61__add_waiting_registered_notification.sql`: `notification.ck_notification_type`, `notification_job.ck_notification_job_notify`, `ck_notification_job_push`에 `WAITING_REGISTERED` 추가(제약을 지우고 다시 만듦. 기존 행 검증을 위해 테이블을 한 번 읽는다).
- `NotificationType.WAITING_REGISTERED`, `Notification.isInboxType`, `MemberNotificationSetting`(필수), `NotificationJobRecorder.isPushTarget`, `PushJobSender` 제목 "웨이팅 번호 발급".
- `CustomerNotificationBatch`(신규), `NotificationBatchRepository`(신규), `NotificationJobRecorder.record(CustomerNotificationBatch)`.
- `WaitingRegisteredPayload`(신규): 본문과 이벤트 생성(문구 "{매장명} 웨이팅 {번호}번이 발급되었습니다.").
- `ReceiptRegistration`: 스위치 `waiting.dispatch.notify.enabled`(기본 false), `Claim.queued`, 발급 루프에서 번호·웨이팅 id를 모아 `bindRegistrations` 뒤에 묶음 이벤트 발행.
- `deploy/docker-compose.yml`: `WAITING_DISPATCH_NOTIFY_ENABLED`(기본 false). 다른 작업자의 줄은 그대로.
- 재조회 API·응답·`Retry-After`는 바꾸지 않았다.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 스위치 기본 꺼짐, 끄면 알림 없음 | `BulkReceiptRegistrationTest.theSwitchIsOffByDefault` | 통과(알림함·NOTIFY 0건) |
| 건별·묶음 쓰기 모두 대기표마다 알림함 1 + NOTIFY 1, 본문 값 | `eachQueuedReceiptGetsExactlyOneIssuedNoticeInBothWritePaths` | 통과(receiptId·번호·웨이팅 id·문구 확인) |
| 즉시 발급(단건 claim) 제외 | `theImmediateSingleClaimAnswers201AndIsNotNotified` | 통과 |
| 묶음 롤백 시 알림 0, 대체 경로에서 건마다 1 | `aRolledBackBatchLeavesNoNoticeAndTheFallbackNotifiesOncePerNumber` | 통과 |
| 워커 전체 흐름(묶음 발급 켬, quantum 64, 202 접수 70건) | `BulkDispatchTest` | 70명 각자 알림함 1건·NOTIFY 1건 |
| 커밋 후에만 SSE 전송, 알림함 저장 | `NotificationJobRecorderTest.batchSendsAfterCommitOnce` | 커밋 전 전송 없음, 커밋 후 1회 SENT |
| 웹 푸시 켬: PUSH 키 = NOTIFY 키 + ":PUSH", 같은 본문 / 호출은 묶음 거부 | `NotificationBatchPushTest` | 통과 |
| 전체 빌드 | `DB_NAME=catchtable_test_b REDIS_PORT=56392 ./gradlew build` | 통과(아래) |

빌드 결과: `./gradlew build` 종료코드 0, `build/test-results/test/*.xml` 집계 테스트 1,451건, 실패 0, 오류 0, 건너뜀 0.

### 알림 기록 비용(참고 수치, 측정 결과 아님)

로컬 맥북 Docker PG에서 임시 테스트로 1,024건 레인을 순차 발급한 시간(두 번째 반복, 한 번 실행). 테스트 설정은 웹 푸시 키가 없어 PUSH 작업 문장은 빠졌다(켜면 묶음당 한 문장 추가).

| quantum | 묶음 발급, 알림 끔 | 묶음 발급, 알림 켬 | 묶음당 추가 |
| --- | --- | --- | --- |
| 64 | 262ms (16.4ms/묶음) | 300ms (18.8ms) | +2.4ms |
| 256 | 99ms (24.8ms) | 121ms (30.3ms) | +5.5ms |

알림을 켜면 묶음 발급 트랜잭션이 대략 15~20% 길어진다(알림함·NOTIFY 두 문장 + 건마다 JSON 본문 만들기). 건별 발급(W2 끔) 수치는 회차 간 차이가 커서(묶음당 66~308ms) 비교에 쓰지 않는다. 대신 건별 발급에서도 알림은 묶음 이벤트 한 번으로 기록되므로 건별 INSERT 왕복이 늘지 않는다.

## 남은 점과 후속 작업

- N2(알림함 id를 eventId로)가 통합되면 묶음 경로의 `// N2 연결 지점`을 맞춰야 한다. 건별 경로와 같은 규칙을 쓰도록 A와 맞춘다.
- 1만 건 폭주에서는 NOTIFY 작업이 1만 건 쌓인다. 전송 워커가 이를 비우는 시간은 D의 측정(N4 지표 `notification` 적체 나이)으로 본다.
- 프런트(E) 구현 전에는 서버를 켜도 대기표 화면은 폴링으로만 넘어간다(계약 4절). 알림함에 모르는 종류가 보일 수 있으므로 프런트는 기본 표시가 필요하다.

## 2026-12-18 후속: N2 재전송과 연결

- `feat/hardening`(8a81e83)과 N2(`고도화-알림` 5fe005a)를 이 브랜치에 합쳤다. `NotificationJobRecorder`에 W1의 `private static inboxKeyOf`와 N2의 `public static inboxKeyOf`가 겹쳐 컴파일이 깨졌다. 두 규칙은 같아(업무 이벤트 키, 없으면 발행 키 + ":" + 종류) N2 쪽만 남겼다. `deploy/docker-compose.yml` 충돌은 W3 시간 한도 줄과 N2 `NOTIFICATION_REPLAY_ENABLED` 줄을 모두 남겼다.
- 묶음 경로의 "N2 연결 지점"을 채웠다. 알림함 묶음 INSERT의 `RETURNING event_key, id`로 받은 id가 있으면 `payloadOf(event, inboxId)`, 없으면(이미 있던 행이라 돌려받지 못함) 건별 경로와 같은 `payloadOf(event)`(재전송을 켜면 알림함에서 id를 조회, 없으면 UUID)를 쓴다. NOTIFY와 PUSH는 같은 본문이라 SSE id·본문 eventId·푸시 tag/eventId가 모두 알림함 id다. 재전송을 끄면 UUID 그대로다.
- 검증: `NotificationBatchPushTest`(재전송 켬: 새 행은 RETURNING id, 이미 있던 행은 조회 id가 NOTIFY·PUSH eventId / 끔: UUID), `WaitingIssuedReplayTest`(재전송 켬 + W1 켬 + 묶음 발급 실제 DB: NOTIFY eventId = 알림함 id, `Last-Event-ID` 재전송으로 `id:{알림함 id}` `event:WAITING_REGISTERED`와 대기표 id·번호가 다시 옴, 상속한 W1 테스트 7건도 재전송 켠 상태로 통과).

## 2026-12-18 후속: 201을 받은 고객에게 가던 알림 (검토 L3)

- 문제: 즉시 경로(`WaitingDispatch.afterCommit`의 단건 claim)보다 워커가 먼저 그 대기표를 잡아 발급하면, 즉시 경로는 claim에 실패한 뒤 조회에서 발급됨을 보고 201을 줬다. 워커는 대기표 고객으로 보고 `WAITING_REGISTERED`도 보내므로 고객은 201과 알림을 둘 다 받았다(계약상 201은 알림 제외).
- 판단: 간단히 막을 수 있어 막았다. 알림 스위치를 켠 서버에서는 즉시 경로가 **직접 발급했을 때만** 201(조회 결과)을 주고, 아니면 접수 때의 202 대기표를 그대로 준다. 이 고객은 알림(또는 재조회)으로 번호를 받는다. 알림 스위치를 끄면 이전처럼 조회 결과를 준다(끈 상태 = 기존).
- 검증: `ImmediateDispatchNoticeTest`(알림 켬 + 워커 선발급 → 202 원래 대기표, 조회 안 함 / 알림 끔 → 조회 결과 / 직접 발급 → 조회 결과).

## 2026-12-19 후속: 같은 접수 재요청 (재검토 F9)

- 확인: 같은 요청 키로 다시 보내면(`created=false`) `afterCommit`은 현재 대기표 조회 결과를 주고, 컨트롤러는 **200**으로 응답한다(201이 아니다). 이미 번호가 발급됐으면 본문에 번호가 있고, 그 고객은 `WAITING_REGISTERED` 알림도 받는다. 멱등 재요청은 현재 상태를 돌려주는 기존 계약이라 고치지 않았다. 프런트에는 같은 번호를 두 경로로 보는 중복 표시만 생긴다. 계약 `contracts/waiting.md` 1절에 적었다.
