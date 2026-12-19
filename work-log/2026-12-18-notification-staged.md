# 알림 단계적 전달 (고도화 N3)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 A. 알림 N3(결정 9, 10). 프런트 계약 `~/orca/experiments/catchtable-hardening/contracts/notification.md` 4~6·9·11절
- 기준 브랜치·커밋·환경: `고도화-알림` (N2 `5fe005a` 위에서 구현, 보고 전 `feat/hardening` `57c3e2c`(W1·N2 연결 포함) 병합), 격리 테스트 DB `catchtable_test_a`·Redis 56391

## 배경과 목표

지금은 고객 알림을 SSE와 웹 푸시로 **동시에** 보내고, 호출은 알림톡도 **즉시 따로** 보낸다. 화면을 보고 있는 고객도 OS 알림·알림톡을 받고(Safari는 화면이 보여도 푸시를 띄움), 알림톡 비용이 호출마다 든다. 반대로 SSE 쓰기가 성공해도 고객이 받았는지는 모른다(N2 실측: 끊긴 연결에도 SENT).

목표: 고객이 받았다고 **확인**(ack)하면 멈추고, 확인이 없을 때만 다음 수단으로 넘어간다. SSE → 3초 → 웹 푸시 → (호출만) 30초 → 알림톡. 스위치 `notification.staged.enabled`(기본 false), 끄면 기존 동시 발송.

## 판단과 근거

- **확인 API**: `POST /api/user/notifications/{notificationId}/ack`, `X-Member-Id`, 본문 `{"channel":"SSE"|"PUSH"}`. 알림함 컨트롤러 관례를 따르고 알림함 id(= N2의 SSE eventId)로 알림을 가리킨다. `update ... where acked_at is null`로 첫 확인만 기록해 동시에 두 번 와도 한 번만 센다. 두 번째부터 204, 없거나 남의 것 404. 확인 시각·경로는 `notification.acked_at`, `ack_channel`(V59).
- **N2가 꺼진 채 N3를 켜면 기동 실패**: 확인은 알림함 id로만 가리킬 수 있다. N2 없이 켜면 탭이 확인할 수 없어 모든 알림이 3초 뒤 푸시·알림톡으로 넘어가는데, 오류 없이 비용만 늘어 알아채기 어렵다. 그래서 무시하지 않고 설정 오류로 기동을 막았다.
- **타이머는 DB 행**: 다음 단계를 업무 TX에서 미리 저장하되 실행 시각을 "보류"(`9999-12-31`, `NotificationStages.HELD`)로 둔다.
  - 웹 푸시: `notification_job.not_before`(V59, NULL = 바로). 가져가기 쿼리 두 개(`lockClaimable`, `lockClaimableRouted`)에 `not_before <= now` 조건을 더했다. 기존 `FOR UPDATE SKIP LOCKED`, lease, 최대 3회가 그대로 적용된다.
  - 알림톡: 기존 `alimtalk_outbox.next_attempt_at`을 보류로 두고 `notification_id`(V59)로 알림과 잇는다. 기존 폴러가 실행 시각이 되면 보낸다.
  - 앞 단계의 **결과를 기록하는 같은 TX**(`NotificationJobProcessor.complete/claim`)에서 다음 단계의 실행 시각을 정한다. 결과 기록과 단계 진행이 함께 커밋·롤백되고, 처리권을 잃은 시도는 결과를 못 남기므로 다음 단계도 두 번 정해지지 않는다(`not_before = HELD`인 행만 바꿈).
  - 앱이 죽어도 행이 남고, 1초 안전망(푸시)과 1초 폴러(알림톡)가 실행 시각이 된 행을 가져간다. 그래서 실제 대기는 3~4초, 30~31초다.
- **단계 규칙** (`NotificationStages.finished`)
  - NOTIFY 결과 SENT → 웹 푸시 `완료 + 3초`. 그 밖(NO_CONNECTION 등) → 바로. 웹 푸시 작업이 없으면(서버 웹 푸시 꺼짐) 같은 시각으로 알림톡.
  - PUSH 결과 SENT → 알림톡 `완료 + 30초`. NO_SUBSCRIPTION·PUSH_REJECTED·ATTEMPTS_EXCEEDED 등 → 바로(구독이 없는 호출은 바로 알림톡). ACKED → 알림톡 없음.
  - 알림톡은 호출(`WAITING_CALLED`)만 기존처럼 저장되므로 다른 알림(W1의 `WAITING_REGISTERED` 포함)은 웹 푸시까지다. 기존 호출 유효성 확인(호출 차수·상태·기한)은 알림톡 폴러에 그대로 있다.
- **경합**
  - 확인이 먼저: 확인 TX가 대기 중(PENDING) 푸시를 `DONE/ACKED`로, 대기 중 알림톡을 `SKIPPED/ACKED`로 바꾼다. 다음 단계 시각을 정하는 UPDATE와 같은 행을 잠그므로 어느 쪽이 먼저 커밋돼도 결과가 하나로 정해진다.
  - 푸시를 이미 가져간 뒤(PROCESSING) 확인: 취소 UPDATE는 PENDING만 바꾸므로, `PushJobSender`가 보내기 직전에 확인 여부를 다시 보고 `ACKED`로 끝낸다. 알림톡도 `claimSend`의 조건과 `skipInactive`에서 확인된 알림이면 보내지 않는다.
  - 확인이 늦음(푸시 이미 보냄): 알림톡만 취소된다. 알림톡까지 이미 나갔으면 확인만 기록한다.
- **N3 서버의 모든 웹 푸시는 `staged: true`**(계약 9절 총괄 결정). 푸시는 SSE로 확인되지 않았을 때만 나가므로 서비스 워커가 보이는 탭이 있어도 띄운다.
- N1(앱 간 전달)·N2(재전송)와 함께: 단계·확인은 모두 DB 행이라 어느 앱이 처리·수신해도 같다. 재전송으로 받은 알림도 탭이 확인하면 남은 단계가 취소된다.

## 실제 변경

- `V59__add_notification_ack_and_staged_delivery.sql`: `notification.acked_at`·`ack_channel`, `notification_job.not_before`, `alimtalk_outbox.notification_id`.
- `NotificationStages`(새): 스위치·N2 확인, 단계 진행, 확인 처리, 지표.
- `NotificationJobRecorder`: 켜면 PUSH를 보류로 저장(건별 경로와 W1 묶음 경로 모두, `NotificationBatchRepository.insertJobs`에 `notBefore`). `AlimtalkOutboxRecorder`·`AlimtalkOutboxRepository.enqueue`: 켜면 알림 id와 함께 보류로 저장. `claimSend`·`skipInactive`: 확인된 알림 제외.
- `NotificationJobProcessor`: 결과 기록 TX에서 `stages.finished`. `PushJobSender`: 확인됐으면 `ACKED`, 켜면 `staged: true`. `NotificationJobResult.ACKED` 추가.
- 확인 API: `UserNotificationInboxController`, `NotificationInboxService.ack`, `NotificationAckRequest`.
- `NotificationJobMetrics`: 가장 오래된 미처리 나이를 실행할 수 있게 된 시각(`greatest(created_at, not_before)`)부터 재고 아직 대기 중인 행은 뺀다. 의도한 3초 대기가 적체로 보이지 않게 한다(건수에는 PENDING으로 들어간다).
- `deploy/docker-compose.yml` `NOTIFICATION_STAGED_ENABLED`(기본 false), Grafana `Staged Delivery`·`Ack Latency p95/p99`, `docs/frontend/feature-17-alimtalk.md` 한 줄.

### 지표

| Micrometer | Prometheus | 의미 |
| --- | --- | --- |
| `notification.acks{channel}` | `notification_acks_total` | 첫 수신 확인 수(SSE: 탭, PUSH: 서비스 워커) |
| `notification.ack.latency{channel}` | `notification_ack_latency_seconds_bucket` | 알림함 생성부터 첫 확인까지(percentile histogram) |
| `notification.staged.escalations{to="push"}` | `notification_staged_escalations_total` | 확인이 없어 웹 푸시 단계를 실제로 실행한 수(구독 없음 포함, 확인으로 멈춘 것 제외) |
| `notification.staged.escalations{to="alimtalk"}` | 같음 | 알림톡을 실제로 발송 시도한 수(첫 시도만) |

웹 푸시로 넘어간 비율 ≈ `escalations{to="push"}` / `notification_job_results_total{lane="notify"}` 합. 알림톡 비율은 호출 알림 수 대비. 앱별 카운터라 `sum`.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 전체 빌드·테스트 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_a … REDIS_PORT=56391 ./gradlew build` | 병합 전 1455건, `feat/hardening` 병합 후 1498건. 둘 다 실패 0, 건너뜀 0 |
| 연결 없음 → 바로 푸시(staged:true) → 30초 뒤 알림톡 | `NotificationStagedTest.withoutAConnectionThePushGoesAtOnceAndTheAlimtalkThirtySecondsLater`(시계를 29초·30초로 옮겨 폴러 실행) | 29초 미발송, 30초 발송, 지표 push +1·alimtalk +1 |
| SSE 후 3초 안 확인 → 푸시·알림톡 취소, 204 멱등, 남의 것 404, 잘못된 channel 400 | `anAckWithinThreeSecondsOfTheSseEventCancelsThePushAndTheAlimtalk` | 통과 |
| 확인 없으면 3초 뒤 푸시 | `withoutAnAckThePushGoesThreeSecondsAfterTheSseEvent`(2초엔 대기, 3초에 SENT) | 통과 |
| 늦은 확인(푸시 뒤) → 알림톡만 취소 | `anAckAfterThePushStopsOnlyTheAlimtalk` | 통과 |
| 가져간 푸시에 확인 → 보내지 않음 | `anAckWhileThePushIsBeingClaimedStopsItBeforeSending` | ACKED, 게이트웨이 호출 없음 |
| N2 없이 켜면 기동 실패 | `stagedDeliveryRequiresReplay` | 통과 |
| W1 묶음 경로 | `NotificationStagedTest.batchedRegisteredNotificationsFollowTheSameStages`(`WAITING_REGISTERED` 묶음 → PUSH 보류 → SSE 결과 시각으로 풀림 → SENT, 알림톡 없음), `NotificationBatchPushTest.withStagedDeliveryBatchPushesAreHeld` | 통과 |
| 끈 상태 = 기존 | `NotificationJobPushRecordTest.stagedOffKeepsConcurrentPush`(PUSH not_before NULL, 확인해도 대기 푸시 유지), 기존 알림·알림톡 테스트 전부(즉시 알림톡 포함) | 통과 |

## 측정 작업자 D용

- 켜기: `NOTIFICATION_REPLAY_ENABLED=true NOTIFICATION_STAGED_ENABLED=true`(여러 대면 `NOTIFICATION_CLUSTER_ENABLED=true`도). 웹 푸시 단계를 보려면 VAPID 키(`WEBPUSH_VAPID_*`), 알림톡 단계는 `ALIMTALK_ENABLED=true`(compose 기본 simulation).
- 부하 클라이언트가 확인을 흉내 내려면 SSE 이벤트를 받은 즉시 `POST /api/user/notifications/{eventId}/ack`(헤더 `X-Member-Id`, 본문 `{"channel":"SSE"}`)를 보낸다. 보내지 않으면 모든 알림이 3초 뒤 푸시로 넘어간다.
- 지표: `notification_acks_total`, `notification_ack_latency_seconds`, `notification_staged_escalations_total{to}`. 푸시 단계는 1초 안전망으로 실행되므로 실제 대기는 3~4초다.

## 남은 점과 후속 작업

- 확인은 "보이는 탭이 받았다/서비스 워커가 띄웠다"까지다. 사용자가 실제로 읽었는지는 알 수 없다.
- 알림톡은 호출만 대상이다(기존 범위). 다른 알림은 웹 푸시가 마지막 단계다.
- 끈 서버에서도 확인 API는 확인 시각을 기록한다(전달에는 영향 없음).

## 2026-12-18 정정: 독립 검토 반영 (M3, M4, L6)

### M3. 끄거나 켠 앱·끈 앱이 섞일 때 보류 단계

- 끈 앱은 기동할 때 남은 보류를 푼다(`NotificationStages.releaseHeldWhenDisabled`, W3의 `clearWhenDisabled`와 같은 방식): PENDING PUSH의 `not_before`를 NULL로, 보류(9999-12-31) 호출 알림톡의 `next_attempt_at`을 지금으로. 끈 앱이 NOTIFY 결과를 기록할 때도 그 알림의 보류 PUSH·알림톡을 바로 푼다. PUSH 결과를 기록할 때도 보류 알림톡을 바로 푼다. 이렇게 하면 끈 앱이 처리한 알림은 기존 동시 발송과 같다(푸시는 SSE 결과 직후, 알림톡은 즉시).
- 섞인 경우 정리:
  - 켠 앱이 저장 → 끈 앱이 SSE 처리: 보류가 풀려 바로 푸시·알림톡(확인 대기 없음).
  - 끈 앱이 저장(보류 없음) → 켠 앱이 처리: 기존 동시 발송 그대로.
  - 확인 API를 끈 앱이 받으면 기록만 하고 취소하지 않는다(켠 앱이 받으면 취소). 단계 조회(`isAcked`)는 켠 앱에서만 한다.
  - 섞인 상태는 롤링 배포 동안만으로 보고, 한쪽으로 맞춘 뒤 측정한다.
- 대가: 끈 상태에서도 NOTIFY·PUSH 결과를 기록할 때 인덱스를 타는 UPDATE가 1~2문장 늘었다(대부분 0행). 동작은 그대로다(끈 상태 테스트 전부 통과).
- 테스트: `aSwitchedOffAppReleasesHeldStages`(기동 해제), `aSwitchedOffAppReleasesTheHeldPushWhenItRecordsTheSseResult`(결과 기록 해제).

### M4. 푸시 레인 깨우기, 호출 상한

- 다음 단계 시각을 정한 TX가 커밋되면 PUSH 레인을 그 시각에 깨운다(`wakePushAfterCommit`, 바로면 즉시, 3초 뒤면 전용 타이머 스레드). 연결 없음 → 즉시 푸시가 1초 안전망을 기다리지 않고, 3초 창도 3~4초가 아니라 3초다(안전망은 그대로 남아 신호를 놓치면 1초 안에 처리). 테스트: `withoutAConnectionThePushGoesAtOnceAndTheAlimtalkThirtySecondsLater`가 수동 깨우기 없이 SENT가 되는지 본다.
- **호출(`WAITING_CALLED`)은 생성 + 3초 상한을 넣었다.** 호출 PUSH는 처음부터 `not_before = 생성 + 3초`로 저장하고, SSE 결과가 더 이른 시각을 정하면 그쪽(`least`)을 쓴다. W1 폭주로 NOTIFY 레인이 밀려도 호출 웹 푸시는 3초 안에 출발한다. 알림톡은 푸시가 SENT이면 그 뒤 +30초다(푸시를 보내지 못한 경우는 아래 2026-12-19 정정 F1). 이유: 호출은 시간 제한(호출 만료)이 있는 유일한 알림이라 SSE 적체를 기다리면 의미가 없다. 대가로 NOTIFY가 3초 넘게 밀리면 SSE와 푸시가 둘 다 갈 수 있다(같은 tag로 한 번만 표시). 다른 알림(`WAITING_REGISTERED` 등)은 SSE 결과를 기다린다. 테스트 `aCallPushGoesThreeSecondsAfterCreationEvenIfTheSseIsStuck`(앞선 NOTIFY를 붙잡아 둔 채 3초에 SENT).
- 측정 해석: 호출 외 알림의 "생성→푸시" 지연은 NOTIFY 레인 적체를 포함한다.

### L6. 확인 API의 회원 식별 (한계)

- ack는 `(id, member_id)`로 소유권을 확인하지만 회원 식별은 기존과 같은 `X-Member-Id` 헤더라 위조하면 남의 알림을 확인 처리해 푸시·알림톡을 막을 수 있다. 같은 헤더로 더 큰 일도 할 수 있어 새 권한은 아니다. N2로 이벤트 id가 순번(알림함 id)이 되어 추측이 쉬워졌다. 푸시 본문의 `memberId`는 구독 브라우저용으로 암호화된다. JWT를 도입할 때 서비스 워커 ack는 `memberId` 대신 알림별 토큰으로 바꿔야 한다.

## 2026-12-19 정정: 수정분 재검토 반영 (F1, F2, F6, F7, F10)

검토 보고서 `~/orca/experiments/catchtable-hardening/review/feat-hardening-bab76f1-fixes.md`.

### F1. 상한으로 먼저 끝난 호출 푸시가 보내지 못했을 때의 알림톡

- 문제(위 M4 절의 "알림톡은 그 뒤 +30초"는 푸시가 SENT일 때만 맞았다): 호출 푸시는 생성 + 3초에 나간다. 웹 푸시 구독이 없으면(`NO_SUBSCRIPTION`) 같은 TX에서 알림톡이 바로 풀려, SSE가 늦게 가거나 SSE를 보낸 지 3초가 안 됐을 때 유료 알림톡이 확인 대기 없이 나갔다.
- 고침: 푸시가 SENT가 아니면 알림톡은 SSE 단계를 따른다.
  - NOTIFY가 SENT로 끝났으면 `max(푸시 결과 시각, SSE 결과 + 3초)`.
  - NOTIFY가 SENT가 아니게(연결 없음 등) 끝났으면 바로(연결 없는 손님은 지금처럼 바로 알림톡).
  - NOTIFY가 아직이면 보류로 두고, NOTIFY 결과를 기록할 때 `SSE 결과 + 3초`(연결 없으면 바로)로 푼다.
- 두 결과 기록 TX가 동시에 와도 한쪽이 보류를 놓치지 않게, 둘 다 먼저 그 알림의 알림톡 행을 `FOR UPDATE`로 잠근 뒤 상대 작업 상태를 읽는다(READ COMMITTED라 잠금 뒤 조회는 먼저 커밋한 쪽을 본다). 잠금 순서는 자기 작업 행 → 알림톡 행으로 같다.
- 테스트: `aCallWithoutSubscriptionStillWaitsForTheSseAckBeforeTheAlimtalk`(SSE 연결 있음·구독 없음·NOTIFY 붙잡음: 3초에 푸시 NO_SUBSCRIPTION → 알림톡 보류 유지, 4초에 미발송, 4초에 SSE SENT → 알림톡 7초, 5초 확인 → 8초에도 미발송·SKIPPED), `aCallWithoutConnectionOrSubscriptionGoesToAlimtalkAtOnce`.

### F2. 깨우기 타이머 합치기

- 단계 해제 뒤 PUSH 레인 깨우기를 250ms 칸으로 합친다. 같은 칸에 이미 예약돼 있으면 새로 예약하지 않는다. 폭주 때 타이머·빈 가져가기 쿼리가 초당 최대 4번으로 묶인다(깨우기는 최대 250ms 늦을 수 있고, 안전망 1초는 그대로). 테스트 `NotificationStagesUnitTest.nearbyWakesAreCoalesced`.

### F6. 끈 상태의 비용

- 끈 상태의 결과 기록은 보류 PUSH 해제 UPDATE(고유 인덱스, 대개 0행) 하나만 한다. 단계 알림톡은 알림함 id로만 이어지므로 재전송이 꺼진 앱에서는 본문 파싱과 알림톡 UPDATE를 하지 않는다. eventId는 숫자인지 먼저 보고 바꾸며 예외를 쓰지 않는다. 남은 UPDATE 하나는 켠 앱이 남긴 보류를 섞인 배포에서 푸는 데(M3) 필요하다. 테스트 `NotificationStagesUnitTest.theSwitchedOffPathDoesOnlyThePushRelease`(JdbcTemplate 호출이 그 UPDATE 하나뿐).

### F7·F10. 배포 주의 (코드 변경 없음)

- **bab76f1(V58.1 포함) 뒤에는 829b074 JAR로 되돌릴 수 없다.** 829b074는 V58.1을 모르는데, 58.1이 그 JAR의 최신 버전(62)보다 작아 future로 무시되지 않아 기동이 실패한다("applied migration not resolved locally"). origin/dev JAR로는 되돌릴 수 있다(V58 이후가 모두 future).
- V62까지 적용된 DB는 V58.1을 위해 다시 만들거나 한 번 `SPRING_FLYWAY_OUT_OF_ORDER=true`로 띄운다. 그동안 cluster를 켠 829b074 앱이 같이 돌면 앱 몫 INSERT가 새 CHECK에 걸려 실패한다(워커 TX라 업무에는 영향 없음, lease 뒤 다른 앱이 처리).
- **롤링 배포 중에는 N3를 켜지 않는다.** origin/dev JAR는 `not_before`를 보지 않아 N3를 켠 새 앱이 보류한 푸시를 바로 보낸다(확인 대기 무시, 오류는 없음). 모든 앱을 새 JAR로 바꾼 뒤 켠다.
