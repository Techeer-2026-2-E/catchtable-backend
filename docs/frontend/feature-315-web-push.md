# #315 — 고객 웹 푸시 프런트 연동

- 확인일: 2026-12-02
- 이슈: [#315](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/315)
- 결정: [노션 ADR "웹 푸시 알림 대상과 전송 방식 (#315)"](https://app.notion.com/p/4191e5a3bb3d80989060d1165eea0d25)
- 대조한 코드: [구독 API](../../src/main/java/com/catchtable/notification/controller/UserPushSubscriptionController.java), [푸시 본문](../../src/main/java/com/catchtable/notification/job/PushJobSender.java)

## 무엇이 바뀌나

탭을 닫아도 알아야 할 고객 알림을 웹 푸시로도 보낸다. SSE는 그대로 오므로 열린 화면의 토스트·갱신은 지금처럼 SSE로 한다.

푸시 대상: `WAITING_CALLED`, `WAITING_CANCELED`, `WAITING_EXPIRED`, `RESERVATION_CHANGED`, `RESERVATION_CANCELED`(점주 취소 또는 환불이 늦게 끝나 확정된 취소만). 본인이 바로 끝낸 취소·확정·순번 변경은 푸시하지 않는다. 점주 대상 푸시는 없다.

## API

| API | 요청 | 응답 |
| --- | --- | --- |
| `GET /api/user/push/vapid-public-key` | 로그인 불필요 | `200 {"enabled": true, "publicKey": "<base64url>"}`. 서버에 키가 없으면 `{"enabled": false, "publicKey": null}` → 구독하지 않는다 |
| `PUT /api/user/members/me/push-subscriptions` | `X-Member-Id`, 본문은 `subscription.toJSON()` 그대로 `{"endpoint", "keys": {"p256dh", "auth"}}` | `204`. 같은 endpoint면 갱신(다른 계정으로 로그인하면 그 계정으로 옮김). 점주 `403 FORBIDDEN_MEMBER_TYPE`, 지원하지 않는 푸시 서비스·잘못된 키 `400 INVALID_PUSH_SUBSCRIPTION` |
| `DELETE /api/user/members/me/push-subscriptions` | `X-Member-Id`, 본문 `{"endpoint": "..."}` | `204`. 없거나 남의 구독이어도 `204` |

- 구독: `registration.pushManager.subscribe({ userVisibleOnly: true, applicationServerKey: publicKey })` 뒤 PUT. 로그인할 때마다 PUT을 다시 불러도 된다.
- 서버 키가 바뀔 수 있다(2026-12-06 노출된 키 교체). 기존 구독의 `subscription.options.applicationServerKey`가 위 `publicKey`와 다르면 ① 기존 endpoint로 DELETE ② `unsubscribe()` ③ 새로 구독하고 PUT 순서로 바꾼다. `unsubscribe()`만으로는 서버에 저장된 옛 구독이 지워지지 않는다. 옛 구독은 푸시 서비스가 403으로 거절하고, 서버는 403 구독을 지우지 않아 알림마다 다시 보낸다.
- 로그아웃: 현재 브라우저 구독의 endpoint로 DELETE를 부른다(회원 유형과 관계없이 호출 가능).
- 허용하는 푸시 서비스: FCM(Chrome), Mozilla(Firefox), Apple(Safari), Windows(Edge). 이 밖의 endpoint는 400.

## 푸시 본문 (`event.data.json()`)

```json
{"title": "웨이팅 호출", "body": "<SSE와 같은 메시지>", "type": "WAITING_CALLED", "targetId": 123, "tag": "<SSE eventId>"}
```

- `title`: 웨이팅 호출·웨이팅 취소·웨이팅 만료·예약 변경·예약 취소.
- 이동 경로는 서버가 주지 않는다. 클릭하면 `type`과 `targetId`(웨이팅 id 또는 예약 id)로 프런트가 화면을 정한다.
- `tag`는 SSE `eventId`와 같다. `showNotification`의 `tag`로 넘겨 같은 알림이 두 번 쌓이지 않게 한다.
- 재전송(`notification.replay.enabled`)을 켠 서버는 `tag`가 알림함 id(숫자 문자열)이고, 본문에 `eventId`(= `tag`)와 `memberId`를 더한다([재전송 기록](../../work-log/2026-12-18-notification-replay.md)).
- 호출 알림은 호출 만료 시각이 지나면 푸시 서비스가 버린다. 나머지는 1일.

## `sw.js` 규칙

- 화면에 보이는(`visibilityState === 'visible'`) 우리 탭이 있으면 OS 알림을 띄우지 않는다. 그 탭은 SSE로 같은 알림을 받는다.
- Safari는 예외로 항상 띄운다. 알림을 띄우지 않은 푸시가 반복되면 Safari가 구독을 끊을 수 있다.

```js
self.addEventListener('push', (event) => {
  const data = event.data.json();
  event.waitUntil((async () => {
    const tabs = await clients.matchAll({ type: 'window', includeUncontrolled: true });
    const visible = tabs.some((tab) => tab.visibilityState === 'visible');
    const safari = /Safari/.test(navigator.userAgent) && !/Chrome|Chromium|Edg/.test(navigator.userAgent);
    if (visible && !safari) return;
    await self.registration.showNotification(data.title, { body: data.body, tag: data.tag, data });
  })());
});
```

## 환경과 제약

- HTTPS(또는 `localhost`)에서만 동작한다. iOS Safari는 홈 화면에 추가한 웹 앱에서만 받는다.
- 알림 권한이 없는 사용자를 위한 별도 대응은 하지 않는다.
- 서버 설정: `WEBPUSH_VAPID_PUBLIC_KEY`, `WEBPUSH_VAPID_PRIVATE_KEY`(P-256, base64url), `WEBPUSH_VAPID_SUBJECT`(`mailto:` 또는 `https:`). 둘 중 하나라도 없으면 웹 푸시는 꺼진다.

## 문서 검증

백엔드 컨트롤러·DTO·`PushJobSender`와 대조했고 상대 링크와 `git diff --check`를 확인했다. 프런트 `sw.js` 구현과 실제 OS 알림 표시는 이 문서 범위 밖이다.
