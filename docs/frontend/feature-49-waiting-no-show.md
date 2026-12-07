# 기능49 — 웨이팅 미응답·노쇼 프런트 연동

- 확인일: 2026-10-27
- 문서 작업 이슈: [#124](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/124)
- 명세: [기능49](https://app.notion.com/3d548d76fa3281d78299dca9955ab4f7)
- 관련: [기존 기능 이슈 #92](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/92)
- 구현 기준: [백엔드 dev@61aaf74](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/61aaf744eab5fbfb8024e1c2fe83b915124c4f41)
- 대조한 코드: [백엔드](../../src/main/java/com/catchtable/waiting/dto/OwnerWaitingNoShowRequest.java), [프런트 초안 e47b63b](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/e47b63b2c546dd5ff3d3b327b0299c5453b3342d/src/features/owner-waiting/api/ownerWaitingApi.ts)

## 목적과 현재 범위

백엔드에 구현된 점주 수동 미응답·노쇼 처리와 프런트 초안의 요청 본문·상태·알림 차이를 정리한다. 자동 만료 자체는 별도 기능이다.

## 연동 계약과 확인 사항

- POST /api/owner/waitings/{waitingId}/no-show에 X-Member-Id와 JSON 본문을 보낸다.
- 본문 예시는 {"reason":"NO_RESPONSE","detail":"호출 후 응답 없음"}이다. reason은 NO_RESPONSE 또는 NO_SHOW, detail은 공백이 아닌 300자 이하다.
- 성공 응답은 200과 종료 결과(waitingId, status, reason, detail, endedAt)다. OwnerWaiting 목록 항목 전체를 반환하는 응답으로 취급하지 않는다.
- 조회되는 종료 상태는 NO_SHOW다. 기존 고객 이벤트명 WAITING_EXPIRED는 유지하므로 이벤트 이름만 보고 상태를 EXPIRED로 저장하지 않는다.
- 같은 종료 재시도와 종료 후 사유 정정을 구분한다. 사유만 정정한 경우 고객 알림·순번 변경을 중복 처리하지 않는다.
- 실제 종료가 커밋되면 남은 고객에게 WAITING_POSITION_CHANGED가 전달된다. 수신 후 payload 또는 순번 조회로 최신 상태를 반영한다.

## 남은 연결

프런트의 사유·설명 입력과 필수 본문 전송을 연결한다. 자동 만료는 #109에서 다루며 이 문서로 구현 완료 처리하지 않는다.

## 문서 검증

컨트롤러·DTO·서비스와 명시한 프런트 소스를 대조했고 상대 링크와 git diff --check를 확인했다. 문서만 변경하므로 앱 테스트를 새로 실행한 것으로 보고하지 않는다. 프런트 저장소 수정·화면 실행·Toss 실행·배포 검증은 포함하지 않는다.

## SSE 수용·전달 계약 보완 — 2026-11-12

> 2026-11-23 갱신. 아래는 V38 원장의 당시 동작이다. 현재 백엔드는 업무와 함께 알림 작업을 저장하고 커밋 뒤 전송한다. 이전 용량 503은 종료됐으며, 재연결 시에는 현재 업무 상태를 조회한다. [현재 SSE 전송 계약](../waiting-sse-durability.md#현재-전송-계약)

`POST /api/owner/waitings/{waitingId}/no-show`는 `X-Member-Id`의 점주 유형·매장 소유권을 검사한다. 진행 중 웨이팅을 실제 종료할 때 종료 상태·원본 이력·V36 사건·SSE 작업을 같은 TX에서 저장한다. SSE 수용 한도에 걸리면 `503 WAITING_SSE_CAPACITY_EXCEEDED`, `Retry-After: 30`이며 해당 TX 전체가 rollback된다. 종료 상태·사유·이력도 수락되지 않는다. 보존 한도는 완료 이력까지 포함하므로 30초 후 자동 해제를 보장하지 않는다.

503 뒤에는 `GET /api/owner/stores/{storeId}/waitings`로 현재 상태를 조회하고, 웨이팅이 아직 CALLED·CONFIRMED로 남아 있고 종료가 여전히 필요할 때만 재시도한다. 응답을 받지 못했을 때도 먼저 이 목록을 조회한다. 이 목록은 당일의 WAITING·CALLED·CONFIRMED만 반환하며, 종료된 웨이팅의 결과를 조회하는 점주 GET은 없다. 웨이팅이 목록에 없으면 종료 결과는 **같은 `reason`·`detail`로** `POST /api/owner/waitings/{waitingId}/no-show`를 다시 보내 받는 200 응답으로 확인한다. 이미 같은 사유로 종료돼 있으면 no-op이다. `reason`·`detail`이 다르면 사유 정정으로 처리되고, 취소·착석처럼 다른 방식으로 끝난 웨이팅은 `409 WAITING_NOT_TERMINABLE`이다. 기존 200의 종료 DTO, 같은 종료의 no-op 재요청, 종료 후 사유 정정 의미는 유지한다. no-op이나 사유만 정정하는 경로에는 새 SSE를 만들지 않으므로 신규 SSE 수용을 요구하지 않는다.

업무 commit 후 고객 `WAITING_EXPIRED`·점주 `WAITING_CHANGED`·남은 고객 순번 SSE는 비동기로 전달되어 HTTP보다 늦을 수 있다. 전송 실패가 이미 commit한 종료를 rollback하지 않으며 성공 응답은 고객 수신 증거가 아니다. SSE 수신·재연결 뒤에는 현재 상태를 재조회한다. [현행 전달·용량·UNKNOWN 계약](../waiting-sse-durability.md)을 따른다.

## 미호출 자동 정리와 종료 사유 표시 — 2026-12-01

[#321](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/321). 한 번도 호출되지 않은 `WAITING`은 매일 06:00(Asia/Seoul)에 접수일(`waitingDate`)이 지난 것만 `NO_SHOW`로 끝난다. 종료 사유는 새 값 `UNATTENDED_EXPIRED`이고 고객·점주 SSE와 순번 변경 이벤트는 보내지 않는다. 오늘 접수 건과 `CALLED`·`CONFIRMED`는 건드리지 않는다.

상태만 보면 점주가 처리한 노쇼, 호출 미응답, 호출 기한 만료와 같은 `NO_SHOW`라서 고객 화면이 "순번 만료"나 "노쇼"로 보일 수 있다. 사유로 구분할 수 있게 고객 응답 두 곳에 `endReason`을 추가했다. 기존 필드는 그대로이고 진행 중인 웨이팅과 예약 항목에서는 `null`이다.

| API | 추가 필드 | 값 |
| --- | --- | --- |
| `GET /api/user/waitings/{waitingId}` (`WaitingPositionResponse`) | `endReason` | `OWNER_CANCELED`, `CUSTOMER_CANCELED`, `NO_RESPONSE`, `NO_SHOW`, `AUTO_EXPIRED`, `UNATTENDED_EXPIRED`, `LEGACY_EXPIRED` 또는 `null` |
| `GET /api/user/reservations` 이용 내역 (`HistoryItemResponse`) | `endReason` | 웨이팅 항목은 위와 같고, 예약 항목은 항상 `null` |

- `status: "NO_SHOW"` + `endReason: "UNATTENDED_EXPIRED"`는 "자동 종료"처럼 호출되지 않았음을 알 수 있는 문구로 보여 준다. 노쇼나 응답 기한 만료 문구를 쓰지 않는다.
- 접수일이 지난 `WAITING`은 06:00 뒤에 이용 내역의 진행 중(`ACTIVE`)에서 종료(`ENDED`)로 옮겨지고, 고객·대기표 취소는 다른 종료 건처럼 409(대기표는 `cancelOutcome: "REJECTED"`)가 된다.
- 점주의 미응답·노쇼 처리(`POST /api/owner/waitings/{waitingId}/no-show`)로 이 건의 사유를 바꿀 수 없다. 호출된 적이 없으므로 `409 WAITING_NOT_TERMINABLE`이다.
- 프런트 화면 반영은 확인하지 않았다. 프런트 담당 확인이 필요하다.
