# 알림 재전송 (고도화 N2)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 A. 알림 N2(결정 7, 8). 프런트 계약 `~/orca/experiments/catchtable-hardening/contracts/notification.md` 1~3절, 10절(구현으로 바뀐 점)
- 기준 브랜치·커밋·환경: `고도화-알림` (`feat/hardening` 293e727 병합 뒤), 격리 테스트 DB `catchtable_test_a`·Redis 56391

## 배경과 목표

SSE가 끊긴 동안 만든 고객 알림은 `NO_CONNECTION`으로 끝나고, 다시 연결해도 받을 수 없었다. 이벤트 id가 UUID라 브라우저가 재연결 때 보내는 `Last-Event-ID`로 "어디까지 받았는지"를 알 수 없었다. 또 연결이 끊긴 것을 서버가 알기 전에는 쓰기가 성공해 `SENT`로 기록되는 경우도 있다(아래 실측). 재연결 때 놓친 고객 알림을 알림함에서 다시 보낸다. 스위치 `notification.replay.enabled`(기본 false).

## 판단과 근거

- **이벤트 id = 알림함 행 id(10진수 문자열)**: 알림함(`notification`)은 영구 보관되고 회원별 id 순서가 있어 "이 id 뒤"를 그대로 물을 수 있다. 알림함 목록 API의 `id`와도 같아 프런트가 맞출 수 있다. 알림함에 없는 이벤트(순번, 점주 갱신)는 SSE `id:`를 보내지 않는다. EventSource는 `id:` 없는 이벤트를 받아도 마지막 id를 유지하므로 순번 갱신이 `Last-Event-ID`를 덮어쓰지 않는다. 본문 `eventId`는 UUID로 남겨 프런트 중복 거르기를 그대로 쓴다.
- **본문을 만드는 시점**: 알림함 저장(`NotificationInboxRecorder`)에 `@Order(HIGHEST_PRECEDENCE)`를 달아 작업 저장(`NotificationJobRecorder`)보다 먼저 실행되게 하고, 같은 TX에서 `(member_id, event_key)` 고유 인덱스로 id를 읽어 본문에 넣는다. 묶음 경로(W1)가 재사용하도록 `NotificationJobRecorder.payloadOf(event, inboxId)`, `inboxKeyOf`, `jobKeyOf`를 공개했다. 대상은 하드코딩한 6종이 아니라 `Notification.isInboxType`(알림함 저장 종류) 기준이다.
- **재전송 범위**: `id > Last-Event-ID`, 삭제 제외, 최근 100건을 id 오름차순으로. 수신 설정을 끈 종류와 끝난 호출(`WAITING_CALLED`의 차수 변경·상태 변경·기한 지남)은 실시간 전송과 같은 판단(`NotificationJobSender.allowsSetting`과 같은 설정 서비스, `activeCallExpiresAt`)으로 뺀다. 본문은 실시간 때 저장한 작업 본문(7일 보관)을 그대로 쓰고 eventId만 알림함 id로 덮는다. 작업이 정리됐으면 알림함 값으로 만들고 payload는 null.
- **재전송 시점과 순서**: 구독이 준비되어 실시간 전송 대상(메모리 목록, N1 연결 등록)에 들어간 **뒤** 조회한다. 먼저 조회하면 조회와 등록 사이에 만든 알림이 빠진다. 대신 실시간 이벤트가 재전송 묶음보다 먼저 갈 수 있다(계약 10절에 변경으로 기록). 재전송은 묶음을 한 번에 써서(`ResponseBodyEmitter.send(Set)`) 한 번만 flush한다.
- **재연결 폭주 제한**: 재전송은 가상 스레드에서 실행하고 동시에 4개까지만 DB를 조회한다(Hikari 풀 12에서 업무 쿼리 몫을 남김). 조회는 `idx_notification_inbox (member_id, id DESC) WHERE deleted_at IS NULL`을 그대로 탄다.
- **앱 간 전달(N1)과의 관계**: 재전송은 DB 알림함 기준이라 다시 연결한 앱이 이전 앱과 달라도 결과가 같다.
- **순번 역전(계약 8절)**: 알림함 id는 `BIGSERIAL`이라 같은 회원의 두 TX가 동시에 커밋되면 작은 id가 늦게 보일 수 있다. 큰 id를 받은 뒤 끊기고, 작은 id의 작업이 그 사이 처리되어 `NO_CONNECTION`이 되고, `Last-Event-ID`=큰 id로 다시 연결하면 작은 id를 놓친다. **최근 10초 안에 만든 알림은 `Last-Event-ID`보다 작아도 다시 보내** 막았다. 업무 TX는 잠금 상한 5초 안에 끝나므로 커밋 지연이 10초를 넘는 경우만 남는다(한계). 대가로 최근 알림이 한 번 더 갈 수 있지만 같은 eventId라 프런트가 거른다.
- `Last-Event-ID` 헤더가 양의 정수면 헤더, 아니면 쿼리 `lastEventId`, 둘 다 아니면 재전송 없음(이전 서버의 UUID가 헤더로 와도 오류 없이 무시).

## 실제 변경

- `NotificationReplayer`(새): 헤더/쿼리 해석, 재전송 조회·거르기·전송, 지표.
- `NotificationController`·`NotificationService`: 구독에 `Last-Event-ID`/`lastEventId`를 받아 준비 뒤 재전송. 점주 구독은 그대로(재전송 없음).
- `NotificationJobRecorder`: 켜면 본문 eventId = 알림함 id. `payloadOf(event, inboxId)` 공개. `NotificationInboxRecorder`에 순서 지정. `NotificationRepository.findIdByMemberIdAndEventKey`, `NotificationMessage.withEventId`.
- `NotificationJobSender`: 켜면 순번·점주 갱신을 `id:` 없이 보낸다. `replayEnabled()` 공개.
- `PushJobSender`: 켜면 푸시 본문에 `eventId`(= tag), `memberId`를 더한다(N3 서비스 워커 확인용).
- `deploy/docker-compose.yml` `NOTIFICATION_REPLAY_ENABLED`(기본 false), Grafana `Notification Replay` 패널, `docs/frontend/feature-315-web-push.md` 한 줄.

### 지표

| Micrometer | Prometheus | 의미 |
| --- | --- | --- |
| `notification.replay.requests` | `notification_replay_requests_total` | 쓸 수 있는 `Last-Event-ID`(또는 쿼리)로 들어온 구독 수(켜져 있을 때만) |
| `notification.replay.events` | `notification_replay_events_total` | 실제로 다시 보낸 이벤트 수 |

앱별 카운터라 Grafana는 `sum`.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 전체 빌드·테스트 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_a … REDIS_PORT=56391 ./gradlew build` | 성공. 테스트 1448건, 실패 0, 건너뜀 0 |
| 끈 상태 = 기존 | `NotificationReplayOffTest`(eventId UUID, 재전송 없음), `NotificationJobSenderTest.fanoutHasNoSseIdWhenReplayIsOn`(끄면 id 있음), `PushJobSenderTest.bodyCarriesEventIdAndMemberWhenReplayIsOn`(끄면 eventId 없음), 기존 알림 테스트 전부 | 통과 |
| eventId = 알림함 id | `NotificationReplayTest.theEventIdOfACustomerNotificationIsItsInboxId`(업무 이벤트 발행 → 작업 본문) | 통과 |
| N1과 함께 켬, 다른 앱으로 재연결 | `NotificationReplayTest.aMemberReconnectingToAnotherAppGetsWhatItMissed`(연결이 다른 앱에 등록된 회원, 이 앱에서 재전송, 순서·본문·지표 확인) | 통과 |
| 100건·삭제·설정·끝난 호출 | `sendsTheLatestHundredInOrderSkippingDeletedDisabledAndStaleCalls` | 통과 |
| 순번 역전 보정 | `recentNotificationsBelowTheLastEventIdAreSentAgain` | 통과 |
| 실제 JAR 2대 | 같은 테스트 DB로 18180·18190, `NOTIFICATION_CLUSTER_ENABLED=true NOTIFICATION_REPLAY_ENABLED=true`. 18180에 구독해 1건 받고 끊음 → 2건 생성 → 18190에 `Last-Event-ID: <첫 id>`로 구독 | 18190이 `connect` 뒤 두 건을 `id:<알림함 id>`로 재전송, 18190 `notification_replay_requests_total 1`, `events_total 2`. 끊은 뒤 만든 두 작업은 18180에서 `SENT`로 기록됨(끊김을 서버가 아직 모름) — 재전송이 필요한 이유. 확인 뒤 앱 종료·데이터 삭제 |

테스트 메모: `ResponseBodyEmitter.send(Set)`는 `synchronized`라, Mockito `verify(timeout/after)`로 기다리면 검증 스레드가 목 객체의 모니터를 잡아 재전송 스레드가 막힌다. 지표로 기다린 뒤 검증한다.

## 측정 작업자 D용

- 켜기: `NOTIFICATION_REPLAY_ENABLED=true`(앱 여러 대면 `NOTIFICATION_CLUSTER_ENABLED=true`와 함께). 끄면 "도입 전".
- 재접속 반복 유실률: 클라이언트가 받은 고객 알림 eventId 집합 vs 알림함(`notification`) 행. 브라우저 EventSource는 자동 재연결 때 `Last-Event-ID`를 보내지만, k6 등 직접 구현한 클라이언트는 마지막 `id:`를 헤더 `Last-Event-ID`(또는 쿼리 `lastEventId`)로 직접 보내야 한다.
- 지표: `notification_replay_requests_total`, `notification_replay_events_total`. 재전송 때문에 같은 eventId가 두 번 올 수 있으니 유실률은 eventId 중복을 제거하고 센다.

## 남은 점과 후속 작업

- 커밋 지연이 10초를 넘는 순번 역전은 막지 못한다.
- 새로 만든 EventSource(페이지 새로고침)는 브라우저가 헤더를 보내지 않으므로, 프런트가 마지막 id를 저장해 `lastEventId`로 넘기지 않으면 재전송되지 않는다(계약 2절, 선택).
- 점주 구독은 재전송하지 않는다(점주 알림은 알림함에 없고 갱신 신호뿐).
- N3에서 푸시 본문의 `staged`와 수신 확인 API를 더한다.

## 2026-12-18 정정: 독립 검토 반영 (L2)

- 재연결할 때 실시간 알림이 재전송 묶음보다 먼저 올 수 있다(구독을 실시간 대상에 먼저 넣기 때문, 계약 10절 변경 1). `WAITING_CALLED`는 끝난 호출을 거르지만 예약 변경·취소는 거르지 않아, 프런트가 도착 순서대로 상태를 덮어쓰면 옛 상태가 마지막에 보일 수 있다. 재연결 폭주 때는 동시 재전송 4개 제한으로 이 지연이 커진다. 프런트는 `connect` 뒤 다시 조회하고 상태는 서버 조회 결과로 정한다(계약에 추가).

## 2026-12-19 정정: connect에 재접속 기준 id (측정 반영)

- 측정(D, e7eea40, n123 + 확인, 앱 1대)에서 끊김·재접속 유실 0.34가 남았다. 원인: 호출 전 고객이 받은 이벤트가 `id:` 없는 `connect`와 순번 갱신(이것도 `id:` 없음)뿐이라 브라우저가 재접속 때 보낼 `Last-Event-ID`가 없었다. 실제 브라우저도 같다. 즉 고객 알림을 한 번도 받지 않고 끊긴 회원의 첫 알림은 재전송되지 않았다. 위 "판단과 근거"의 재전송 설명은 이 경우를 놓쳤다.
- 고침(`notification.replay.enabled`를 켠 서버만): `connect` 이벤트에 `id:`를 붙인다. 새 연결은 그 회원의 현재 최대 알림함 id(없으면 0), 재접속은 받은 기준 그대로(최대값으로 앞서가면 재전송 묶음을 받기 전에 다시 끊길 때 그 사이 알림을 잃는다). `Last-Event-ID: 0`도 유효한 기준으로 받는다(그 뒤 최근 100건, 설정·끝난 호출 제외 규칙 그대로).
- 순서: `connect`는 구독 요청 처리 중에 먼저 쓰이고, 재전송은 구독이 준비된 뒤 별도 스레드에서 돈다. 그래서 `connect` → 재전송이 지켜진다(실시간이 재전송보다 먼저 올 수 있음은 그대로).
- 비용: 재전송을 켠 서버의 새 연결마다 `max(id)` 조회 1번(`idx_notification_inbox (member_id, id DESC)`).
- 남는 틈: 새 연결에서 최대 id를 읽은 뒤 구독이 준비되기 전(수 ms) 만든 알림은 이 연결로 가지 않고 `NO_CONNECTION`이 될 수 있다. 다음 재접속에서 `connect`의 id 기준으로 재전송된다.
- 테스트: `SseReplayHttpTest`(실제 서블릿: 알림 없던 회원이 `id:0` connect만 받고 끊김 → 알림 생성 → `Last-Event-ID: 0`으로 재접속 → connect 다음 프레임이 그 알림, 이후 새 연결은 최대 id), `NotificationReplayTest.zeroMeansTheLatestHundred`, 끈 상태는 `SseSubscriptionHttpTest`(connect에 `id:` 없음)·`NotificationReplayOffTest`.
- 측정 주의: 부하 클라이언트는 `connect`의 `id:`도 마지막 id로 기억해 재접속 때 `Last-Event-ID`로 보내야 한다.
