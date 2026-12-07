# catchtable-backend

Techeer 2026-2 E팀 

레스토랑 예약·웨이팅 서비스를 만드는 Java 21 / Spring Boot 백엔드다.

## 처음 읽을 문서

| 목적 | 문서 |
| --- | --- |
| 구성·실행·검증·Notion 정본·브랜치 기준 | [프로젝트 기준](docs/PROJECT.md) |
| Codex·Claude Code 공통 작업 규칙 | [AGENTS.md](AGENTS.md) |
| 팀원의 도구 준비와 작업 순서 | [AI 협업 안내](docs/ai-workflow.md) |
| 변경 이유와 검증 근거 | [작업 기록](work-log/README.md), [기존 개발 의사결정 기록](docs/development-decisions.md) |
| 문서 차이와 결정·확인 경로 | [확인할 사항](docs/OPEN_ITEMS.md) |
| EC2 배포(Docker Compose) | [배포 안내](deploy/README.md) |

## 작업 흐름

1. Notion 명세와 이슈에서 문제·범위·완료 조건을 확인한다. AI 요청에는 [작업 지시 양식](docs/templates/task-brief.md)을 사용할 수 있다.
2. 관련 코드·테스트·기록을 읽고 변경한다. 앱 테스트는 [격리된 테스트 DB](docs/PROJECT.md#검증)에서 실행한다.
3. [PR 양식](.github/pull_request_template.md)에 결과와 검증을 적는다. 중요한 변경은 [work-log](work-log/README.md)도 연결하고, 작은 수정은 PR 본문으로 마친다.

요구사항은 Notion, 구현은 현재 코드, 진행 상태는 이슈·PR에서 확인한다. 선택 CI와 개인 메모 양식은 [선택 항목](docs/ai-workflow.md#선택-항목)에 있다.

## 로컬 예약 API 확인

고정 목 계정은 고객 `id=1`, 점주 `id=2`를 사용한다. 운영·CI에는 목 데이터를 자동으로 넣지 않는다.

```bash
docker compose up -d
./gradlew bootRun
```

애플리케이션이 시작되어 Flyway 적용이 끝나면 다른 터미널에서 목 데이터를 넣는다.

```bash
docker compose exec -T postgres psql -U catchtable -d catchtable < scripts/local-seed.sql
```

목 매장은 `id=1`이고 매일 09:00~22:00에 운영한다. 2인·4인·6인 테이블이 하나씩 생성된다. 같은 목 데이터에는 재실행할 수 있다. 기존 계정·매장·테이블·영업시간이 목 데이터와 충돌하면 전체 삽입을 롤백하므로, 기존 데이터를 유지하고 별도의 빈 로컬 DB에서 실행한다.

공공데이터 매장(서울시 일반음식점 인허가 CSV)과 데모 입점 매장은 목 데이터 다음에 넣는다. 목 매장이 `id=1`을 쓰므로 순서를 바꾸지 않는다.

```bash
./gradlew bootRun --args='--catchtable.store-import.path="/경로/서울시 일반음식점 인허가 정보.csv"'
docker compose exec -T postgres psql -U catchtable -d catchtable < scripts/local-demo-seed.sql
```

데모 시드는 서울 10개 지역(강남역·성수·홍대입구·잠실·종각·여의도·이태원·신촌·건대입구·압구정로데오) 근처 공공데이터 매장 일부(약 120곳)에 데모 점주(`demo-owner-*@local.test`)를 연결하고 테이블·영업시간·메뉴·방문 완료 예약·리뷰를 채운다. 메뉴·리뷰는 템플릿으로 만든 가짜 데이터라 로컬 확인용으로만 쓴다. 나머지 매장은 미입점(검색·지도만)으로 남는다. 이미 데모 매장이 있는 지역은 건너뛰므로 지역을 추가한 뒤 다시 실행하면 새 지역만 들어간다. 양식·일식 데모 매장은 예약금(양식 2만 원, 일식 1만 원)을 받아 토스 결제 흐름을 확인할 수 있다. 목 점주(`id=2`)가 있으면 이 중 지역별 1곳(홍대 한식·성수 카페·강남역 일식)을 목 점주 매장으로 넘긴다. 프런트 `VITE_OWNER_STORE_IDS`에 그 매장 id를 넣어 점주 화면에서 확인한다. 두 단계 모두 다시 실행해도 데이터가 늘지 않는다.

## 매장 키워드 검색 (OpenSearch, 선택)

기본은 DB 검색이다. OpenSearch로 키워드 검색을 확인할 때만 아래처럼 실행한다. 점주의 매장·메뉴 수정과 웨이팅 접수 변경은 Outbox(`store_search_outbox`)를 거쳐 1초 간격으로 자동 반영된다. 공공데이터 대량 적재와 SQL 스크립트로 바꾼 데이터는 자동 반영되지 않으므로 적재 후 전체 재색인한다.

```bash
docker compose --profile search up -d
SEARCH_ENGINE=opensearch ./gradlew bootRun --args='--catchtable.search.reindex=true'
```

설계·검증은 [작업 기록](work-log/286-opensearch-keyword-search.md)에 있다.

## 점주 웨이팅과 예약 선점·변경

정책 선택, 프런트 연동 계약, 팀 논의 대기 항목은 [개발 의사결정 기록](docs/development-decisions.md)에 모았다.

- 점주 대기 목록: `GET /api/owner/stores/{storeId}/waitings`. `X-Member-Id`로 점주 유형·소유권을 확인한다. 당일 활성 팀과 인원이 맞는 테이블 목록을 반환한다.
- 목록 SSE: `GET /api/owner/stores/{storeId}/waitings/subscribe?memberId={ownerId}`. `connect`와 `WAITING_CHANGED` 이벤트를 받으면 목록을 재조회한다.
- 점주 취소: `DELETE /api/owner/waitings/{waitingId}`, 본문 `{"reason":"매장 사정"}`. 미응답·노쇼: `POST /api/owner/waitings/{waitingId}/no-show`, 본문 `{"reason":"NO_RESPONSE","detail":"호출 후 응답 없음"}`. 자세한 종료 계약은 의사결정 기록을 참고한다.
- 점주 취소·미응답·노쇼 종료가 커밋되면 같은 매장·날짜의 남은 고객에게 `WAITING_POSITION_CHANGED` SSE를 보낸다. `payload`에 `waitingId`, `currentPosition`, `teamsAhead`, `status`를 담으며, 종료 재요청이나 사유만 정정한 경우에는 다시 보내지 않는다.
- 선점 생성: `POST /api/user/reservations/holds`, 본문은 기존 예약 생성과 같은 `storeId`, `reservationStartAt`, `partySize`. 본인 선점 조회·해제: `GET`, `DELETE /api/user/reservations/holds/{holdId}`. 모두 `X-Member-Id`를 받는다.
- 선점은 `PENDING_PAYMENT` 예약 자체다. `holdId`와 `reservationId`가 같고, 생성 시각부터 5분인 `expiresAt`과 `serverTime`, `remainingSeconds`를 반환한다. 조회·재접속으로 기한이 연장되지 않는다. 명시적 해제는 `CANCELLED`, 시간 만료는 `EXPIRED`다. 반환된 테이블은 다시 예약할 수 있고 무료 예약은 즉시 확정된다.
- 예약 변경: `PATCH /api/owner/reservations/{reservationId}`, `X-Member-Id`와 본문 `{"reservationStartAt":"2026-10-20T18:00:00+09:00","partySize":4}`. 한 필드만 보내도 된다. 새 조건에 맞는 테이블 확보와 예약 변경이 함께 커밋되며, 실패하면 기존 예약을 유지한다. 성공하면 고객에게 `RESERVATION_CHANGED` SSE를 보낸다.

예약 변경은 미입장 확정 예약에 한정한다. 인원만 변경하면 기존 시작·종료 시각을 유지하고, 시간을 변경하면 매장 정책을 만족하는 미래 시각이어야 한다. 두 경우 모두 수용 가능한 빈 테이블을 확보해야 변경되며, 실패하면 기존 예약을 유지한다. 판단과 검증은 [기능37 작업 기록](work-log/66-post-start-reservation-change.md)에 남겼다. 승인 진행·결과 불명인 선점은 원래 자리를 보존하며 자동 만료·명시적 해제·다른 예약의 재배정을 차단한다. 결제 준비·승인·재확인과 환불 실행의 현재 계약은 [예약금 결제 연동](docs/frontend/feature-10-deposit-payment.md)과 [환불 실행](docs/frontend/feature-60-refund-execution.md)을 따른다.

마이그레이션은 `V12`(웨이팅 종료 이력), `V13`(호출 도착 제한시간), `V14`(웨이팅 호출), `V15`(예약 선점) 순서다. 예약 선점은 새로 반영된 호출 기능과 번호가 겹치지 않도록 기존 V13에서 V15로 옮겼다.

예약의 최초 예약금액·환불 정책 보관은 `V20`과 생성 시 입력하는 스냅샷 필드로 준비했다. 무료 즉시 확정은 금액 0·정책 없음으로 기록한다. 기존 행·정책 미연결 선점은 금액을 추정하지 않는다. 예약금을 받는 매장의 선점(`POST /api/user/reservations/holds`)은 매장 설정의 금액·정책을 스냅샷으로 저장하고, `POST /api/user/payments/prepare`가 그 스냅샷으로 주문을 만든다. `POST /api/user/payments/confirm`은 이미 저장된 올바른 주문·유료 스냅샷을 대상으로 `X-Member-Id`와 `{orderId,paymentKey,amount}`를 검증한다. 원래5분 내 시작을 `V24`에 기록하고 트랜잭션 밖 공통 승인 후 `DONE`만 같은 자리에 한 번 확정한다. `READY`·결과 불명은 자리 보존·409, 확인된 실패는 기존 해제 경로로 반환한다. V20의 공유 적용 이력과 V22 이후 적용 전략은 미확정이며 원본 V20을 보존했다. 따라서 이 소스는 배포·기존 DB upgrade 준비 완료가 아니다. [기능10 작업 기록](work-log/65-deposit-snapshot.md)에 검증과 경계를 남겼다.

## 점주 예약 취소 알림

점주가 예약을 취소하면 커밋 후 예약 고객에게 `RESERVATION_CANCELED` SSE 이벤트를 한 번 보낸다. `targetId`는 예약 ID이며 `message`에 취소 사유가 포함된다. 같은 취소를 재요청해도 알림을 다시 보내지 않는다.

클라이언트는 알림 수신 또는 SSE의 `connect` 이벤트 수신 후 `GET /api/user/reservations/{reservationId}`를 호출해 최신 상태와 취소 사유를 갱신한다. 기존 P1 고객 API처럼 `X-Member-Id` 헤더를 사용하며 본인 예약만 조회할 수 있다.

고객·점주 예약 취소는 최초 예약금 조건과 승인 원장을 확인한다. 무료·정책상 추가 환불 0원·필요 환불이 이미 확인된 경우에만 예약 취소와 자리 반환을 커밋한다. 추가 환불이 남으면 `409 REFUND_NOT_COMPLETED`, 원본·결과를 신뢰할 수 없으면 `409 REFUND_DATA_NOT_READY`이며 기존 예약·자리를 유지한다. 취소 요청에 `Idempotency-Key` 헤더를 붙이면 필요한 환불을 먼저 실행한 뒤 취소한다([환불 실행 계약](docs/frontend/feature-60-refund-execution.md)). [기능60 취소 경계 작업 기록](work-log/68-refund-before-cancellation.md)에 잠금 순서와 남은 공통 계약을 남겼다.

## 취소 시점별 환불금 계산

기능61의 환불 계산기는 예약 당시 금액·정책과 변경 후 방문일을 기준으로 원 미만을 버린 뒤 기환불액을 차감한다. 점주 취소는 원결제액을 총 환불 한도로 사용한다. `GET /api/user/reservations/{reservationId}/refund-preview`는 본인·시작 전·미입장 확정 예약의 추가 예상액을 제공한다. REQUESTED/UNKNOWN은409로 차단하며 실제 환불은 실행하지 않는다. [기능61 작업 기록](work-log/67-refund-calculation.md)에 판단·검증·연동 조건을 남겼다.
