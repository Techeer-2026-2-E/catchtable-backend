# 기능44 — 점주 대기 고객 목록 프런트 연동

- 확인일: 2026-10-27
- 문서 작업 이슈: [#123](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/123)
- 명세: [기능44](https://app.notion.com/3d548d76fa328152bfb5fd066d2d85e4)
- 관련: [기존 목록 구현 PR #94](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/94)
- 구현 기준: [백엔드 dev@61aaf74](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/61aaf744eab5fbfb8024e1c2fe83b915124c4f41)
- 대조한 코드: [백엔드](../../src/main/java/com/catchtable/waiting/dto/OwnerWaitingResponse.java), [프런트 초안 e47b63b](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/e47b63b2c546dd5ff3d3b327b0299c5453b3342d/src/features/owner-waiting/hooks/useOwnerWaitings.ts)

## 목적과 현재 범위

현재 백엔드의 점주 대기 목록·SSE를 기준으로 프런트 초안의 필드와 10초 폴링 연결을 정리한다. 기존 백엔드 목록을 다시 구현하는 작업이 아니다.

## 연동 계약과 확인 사항

- GET /api/owner/stores/{storeId}/waitings는 X-Member-Id를 받고 점주 유형과 매장 소유권을 검사한다. 한국 시간 당일의 활성 대기 목록을 반환한다.
- 목록의 id, waitingNumber, partySize를 프런트 초안의 waitingId, waitNumber, partyCount와 맞춰야 한다. 응답에 없는 memberId를 제공된 값으로 가정하지 않는다. customerPhone은 아래 호출 알림 실패 건에만 있다.
- 점주 구독은 GET /api/owner/stores/{storeId}/waitings/subscribe?memberId={ownerId}다. connect와 WAITING_CHANGED 수신 시 해당 매장 목록을 다시 조회한다.
- 고객 전용 SSE 구독만으로 점주 목록을 갱신할 수는 없다. 재연결 시에도 재조회하며 누락 이벤트 재생을 전제로 하지 않는다.
- compatibleTables는 설정과 인원이 맞는 테이블이며 실제 공석을 보장하는 필드가 아니다.

## 남은 연결

프런트의 필드 매핑과 점주 구독 연결, 다른 담당자의 상태 변경 이벤트 연결은 각 실제 구현에서 확인한다. 기능16 순번 알림 이슈 #84와 기능44 목록은 별도 범위다.

## 문서 검증

컨트롤러·DTO·서비스와 명시한 프런트 소스를 대조했고 상대 링크와 git diff --check를 확인했다. 문서만 변경하므로 앱 테스트를 새로 실행한 것으로 보고하지 않는다. 프런트 저장소 수정·화면 실행·Toss 실행·배포 검증은 포함하지 않는다.

## 웨이팅 SSE 전달 보완 — 2026-11-11

> 2026-11-23 갱신. 아래는 V38 원장의 당시 동작이다. 현재 백엔드는 업무와 함께 알림 작업을 저장하고 커밋 뒤 전송한다. 이전 용량 503은 종료됐으며, 재연결 시에는 현재 업무 상태를 조회한다. [현재 SSE 전송 계약](../waiting-sse-durability.md#현재-전송-계약)

웨이팅 업무와 알림 작업을 함께 저장하고 전용 worker가 비동기로 전달하므로 HTTP 응답보다 알림이 늦을 수 있다. 이벤트명·payload·수신 설정 정책과 재연결 후 재조회 계약은 유지한다. 용량 초과 시 관련 업무는 rollback되고 `503 WAITING_SSE_CAPACITY_EXCEEDED`와 `Retry-After: 30`을 반환한다. 재시도 전에 현재 상태를 조회하며, 고객 수신 보장이나 과거 이벤트 재생으로 해석하지 않는다. [동작·운영 계약](../waiting-sse-durability.md)을 참고한다.

## 호출 알림 실패 표시 — 2026-12-01

이슈 #312. 호출 알림톡(대체 문자 포함)이 최종 실패하면 점주가 직접 고객에게 연락하도록 목록에 표시한다.

| 필드 | 의미 |
| --- | --- |
| `callNoticeFailed` | 현재 호출의 마지막 알림 발송이 최종 `FAILED`이고 웨이팅이 `CALLED`이면 `true` |
| `customerPhone` | `callNoticeFailed=true`일 때만 고객 전화번호, 그 외 `null` |

- 최종 실패가 기록되면 같은 트랜잭션에 점주 `WAITING_CHANGED`를 기록한다. 점주 화면은 기존처럼 목록을 다시 조회하면 된다. 같은 실패 보고가 중복으로 와도 한 번만 기록한다.
- 발송 대기·결과 불명(`UNKNOWN`)·생략은 실패로 표시하지 않는다. 재호출하면 새 발송이 진행되는 동안 `false`로 돌아간다.
- 별도 조치 기록 API는 없다. 점주가 연락한 뒤의 입장·노쇼·취소 처리가 결과 기록이다.
- 고객 알림함에는 호출 알림이 발송 결과와 관계없이 남는다.
