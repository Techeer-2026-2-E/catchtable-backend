# 기능10 — 예약금 가결제 프런트 연동

## 2026-12-01 추가 — 실제 앱의 Toss 테스트 결제 확인

프런트 `dev` 화면에서 개별 연동 테스트 키로 결제창 인증을 진행했다. 정상 승인→1회 확정→부분 환불→취소 시 남은 금액 환불·자리 반환, 결제창 닫기 뒤 선점 유지와 명시적 해제, 만료 뒤 승인 거절과 자리 반환을 확인했다. 이어서 로컬 중계기로 승인 응답 유실 뒤 다시 확인·앱 재시작 자동 재확인 복구와, 만료 전 시작한 승인이 만료 뒤 `DONE`이 될 때의 1회 확정(결정 5A)도 확인했다. 웹훅 실수신·배포는 제외했다. [검증 기록](../../work-log/2026-12-01-toss-app-e2e.md)을 따른다.

## 2026-11-11 추가 — PG 한도 거절과 완료 승인 재요청

`POST /api/user/payments/confirm`에서 새 외부 승인에 사용할 용량이 없으면 `503 PAYMENT_CAPACITY_EXCEEDED`, `Retry-After: 1`을 반환한다. 새 승인 요청은 이때 PG를 호출하거나 승인 보호를 새로 저장하지 않는다. 기존 `TIMEOUT` 등 결과 불명 시도의 보호와 원래 주문·결제 키는 유지한다. 503은 결제 실패 확정이 아니므로 새 결제나 새 키를 만들지 말고, 최소 1초 뒤 **같은 orderId·paymentKey·amount**로 재시도한다. 과거 요청의 결과가 불명확하면 기존 `POST /api/user/payments/{paymentId}/sync` 및 결제 상세 조회로 먼저 확인한다.

이미 `DONE`인 같은 승인의 재요청은 PG admission 없이 기존 응답200을 반환한다. 소유권·입력·금액·결제 키·예약 스냅샷·승인 보호 검증은 기존대로 유지하므로 잘못된 요청까지 성공하는 경로가 아니다. 신규 승인에 대한 보호 저장 전 admission 원칙도 유지한다. 전송 후 응답 유실/전체 시간 제한은 기존 결과 불명409 계약이며 503과 구분한다. 구현·검증 및 로컬/배포 경계는 [PG 장애 격리 작업 기록](../../work-log/2026-11-11-payment-isolation.md)을 따른다.

## 2026-11-05 추가 — 결제 전 정책 고지와 미확정 승인 환불

같은 통합 작업에서 사용자가 결제 전 환불 기준 표시와 `refundRequired` 결제의 **고객 직접 전액 환불 요청**까지 구현하도록 범위를 확대했다. prepare 응답에 최초 선점의 `refundPolicy`, `refundPolicyName`, `refundRules`, `refundPolicyNotice`를 추가했다. 최초 금액·주문·기한과 신규201/READY 재사용200은 유지한다. 정책 종류별 기존 계산 규칙을 서버에서 함께 제공하며 프런트가 임의 비율로 계산하지 않는다.

미확정 승인 환불은 `POST/GET /api/user/payments/{paymentId}/unconfirmed-refund`를 사용한다. 신규 POST의202는 접수이며 환불 완료가 아니다. 예약 환불 의도·변경 동결·아웃박스를 같은 DB 트랜잭션으로 저장하고 커밋 뒤 기존 공통 환불·재확인으로 전달한다. 일반 예약 취소의 정책 환불과 구분하며 터미널 예약·새 선점은 변경하지 않는다. [추가 API·정책·재시도 계약](unconfirmed-refund.md)과 [통합 작업 기록](../../work-log/2026-11-05-hold-integration.md#2026-11-05-추가--정책-고지와-미확정-승인-환불)을 따른다.

추가 구현의 최종 로컬 검증은 백엔드 전체936개·프런트31개, 실제 앱/fake PG의 Playwright4개다. 아래166개/22개/7개는 추가 구현 전 1차 검증으로 보존하며 합산하지 않는다. 실제 Toss 인증·정상 앱 승인/양수 환불·실제 PG 재시작 복구는 계속 보류다. 백엔드 V33과 API를 먼저 적용해야 새 프런트에서 결제 전 정책을 확인하고 결제를 시작할 수 있다.

## 2026-11-05 선점·결제 프런트 로컬 후속

사용자가 프런트 범위를 확대해 기존 로컬 `feat/p2-paid-flow`의 유료 화면을 재사용·보완했다. SDK 초기화 뒤 같은 READY/남은 시간을 서버에서 재확인하며0초·승인 보호에서는 새 결제를 시작하지 않는다. HTTP5xx·응답 유실은 실패/반환으로 단정하지 않고, 승인 보호로 취소가 거절되면 상태를 재조회한다. 기존 결제 탐색은 첫50건 이후도 조회한다. 실제 API 모드의 키 누락을 합성 키 승인으로 대체하지 않는다.

현재 백엔드 `6b257dc9`·실제 기능33 설정·일회용 PostgreSQL16·fake PG로 Playwright7개 흐름과 백엔드166개를 확인했다. 프런트 자동 검사22개·lint·build도 통과했다. 상세 범위·최초 재현 실패·Clock 전진·502 치환의 한계는 [통합 후속 기록](../../work-log/2026-11-05-hold-integration.md)에 남겼다. 프런트 원격 dev는 확인 시점 `015f333`이며 이 로컬 결과를 원격 머지·CI·실제 Toss·배포 완료로 표시하지 않는다. Toss 인증은 계속 보류다. 아래 날짜별 원문은 당시 기록으로 보존한다.

## 2026-11-05 로컬 실행 확인

기준 `dev@355a582`에서 실제 매장 정책 API → 유료 선점 → prepare의 최초 금액·주문·기한 유지, 실제 5분 만료 → 자리 복구 → 같은 시간 재선점을 확인했다. 의도적으로 존재하지 않는 테스트 paymentKey에 대한 **실제 Toss의 `404 NOT_FOUND_PAYMENT_SESSION`**도 결제 `FAILED`·예약 `CANCELLED`로 정산되고 반복 confirm은409, 같은 시간 재선점은 성공했다. 카드사 승인 거절을 재현한 결과는 아니다.

기능33 구현 대기는 해소됐다. 공개 키의 SDK 초기화500 이후 API 개별 연동 테스트 키를 별도 확인해 결제창을 열었고, 임시 검증기의 본문 전달·시각 처리 오류를 보완했다. 새 선점의 준비 검사와 테스트 카드사 화면까지 확인한 뒤 사용자가 재인증을 나중에 진행하도록 선택했다. 실제 앱의 정상 승인·예약 확정·응답 유실/재시작 복구는 미수행이다. 환경·최초 실패·남은 조건은 [11월 5일 검증 기록](../../work-log/2026-11-05-p2-app-toss-verification.md)을 따른다. 아래 11월 4일 API 계약은 유지하며 이전 날짜의 미머지·공급자 없음 표시는 당시 기록이다.

## 2026-11-04 현재 계약

기반은 [dev a3ce022](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/a3ce0224fdcbebb9694d06ef4d5f1daa48996976)다. [기능33 PR #242](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/242)의 실제 매장 예약금 설정과 운영 `StoreDepositTermsReader`가 연결됐다. 빈 본문·해석 실패를 결과 불명으로 처리하는 [PR #235](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/235)도 머지됐다. 아래 11월 3일 이전의 공급자 없음·PG 미검증·미머지 표시는 당시 기록이다.

### 실제 매장 설정으로 시작하는 결제

점주 설정은 `GET/PUT /api/owner/stores/{storeId}/deposit-policy`다. PUT 본문은 다음 형식이다.

```json
{"depositEnabled":true,"depositAmount":10001,"refundPolicy":"STANDARD"}
```

사용 시 금액은 양수이고 정책은 `FLEXIBLE`·`STANDARD`·`STRICT` 중 하나다. 미사용은 `{"depositEnabled":false}`로 저장하며 응답의 금액은 0·정책은 null이다. 기존 매장은 V31에서 미사용으로 채워진다. 정책 컨트롤러의 현재 검사는 소유자가 있는 관리 매장 여부이며 JWT 사용자 권한과 연결된 API로 간주하지 않는다.

- 유료 매장: 기존 즉시확정 생성은 `409 RESERVATION_PAYMENT_REQUIRED`다. `POST /api/user/reservations/holds` → `prepare` → Toss 인증 → `confirm` → 예약 확정 순서로 호출한다.
- 무료 매장: 기존 무료 즉시확정·일반 선점 동작을 유지한다. 원본 없는 일반 선점을 prepare로 유료 전환하지 않는다.
- 최초 선점에 저장한 **예약 건당 금액·환불 정책·5분 기한**을 사용한다. 인원수로 금액을 곱하거나 이후 매장 설정으로 기존 예약을 바꾸지 않는다. 화면은 결제 금액을 `prepare.amount`에서 받는다.

회원 식별·동일 READY 주문 재사용·승인 중 선점 보호·환불 멱등키의 요청/응답은 아래 [11월 3일 계약](#2026-11-03-현재-계약)을 유지한다. 제품 프런트의 당시 호출부 조사도 11월 3일 스냅샷이며 이번에 화면을 다시 검증한 결과는 아니다.

### 확인한 근거와 남은 검증

- **실제 매장 설정부터 백엔드 흐름:** [통합 테스트 PR #243](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/243)의 신규 4개가 실제 정책 API와 운영 리더를 사용해 prepare·중복 승인·변경 후 부분/전액 환불·거절 반환·결과 불명 보호를 확인한다. PG 응답만 fake다. 새 일회용 PostgreSQL16의 전체 빌드는 81클래스 859개·실패/오류/건너뜀0이다. [검증 기록](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/38fe2b89f1b8cbadd58b620d0a237fc70ede42a9/work-log/2026-11-04-store-deposit-payment-flow.md)을 따른다.
- **실제 Toss 독립 통신:** 11월 3일 사용자의 SDK 인증과 기존 Java 클라이언트로 승인·부분 취소·나머지/처음부터 전액 취소·같은 키 재요청·paymentKey 조회를 실행했다. 최종 잔액은 0원이다. Spring 앱·DB 없이 실행한 결과이며 [PR #238](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/238)의 [기록](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/24531dca1e64831b44ca802d96b6676611535241/work-log/2026-11-03-toss-independent-validation.md)에 원본 범위와 최초 실패·후속 성공을 보존했다.

두 검증을 실제 매장 설정 → 서비스 앱 → Toss → 예약 취소까지 한 번에 실행한 결과로 합치지 않는다. 독립 PG 검증에 사용한 gsk 키는 orderId 조회를 지원하지 않아 `404 NOT_FOUND_MERCHANT`였다. 승인된 결제의 paymentKey 조회·승인·취소는 지원한다. 제품 프런트·공유 DB 적용·배포도 별도 확인이며 각 PR의 CI·리뷰·머지 상태는 해당 PR에서 확인한다.

### 승인 응답이 유실된 예약의 재확인

결제 행의 paymentKey가 아직 없어도 예약에 사전 저장한 승인 요청 키가 있고 결제 ID·주문번호가 같은 승인 요청이면, sync·자동 재확인·웹훅 처리에서 그 키로 paymentKey 조회를 사용한다. 승인 결과와 원래 예약 조건은 기존 정산 검증을 거치며, 조회 중 잠금이나 트랜잭션을 유지하지 않는다. 이미 저장된 결제 행의 키가 있으면 그 키가 우선이다. 따라서 이 원본을 가진 정상 예약금 흐름은 gsk 키로도 재확인할 수 있다.

같은 요청임을 확인할 수 없거나 저장 원본이 없으면 기존 orderId 조회를 유지한다. 이 경로에는 [API 개별 연동 sk 키](https://docs.tosspayments.com/reference#orderid로-결제-조회)가 필요하며, 다른 승인 요청의 키를 빌리거나 임의 성공·실패로 처리하지 않는다. [승인 요청 키 복구 검증](../../work-log/65-request-key-recovery.md)에 회귀와 확인 범위를 남긴다.

## 2026-11-03 후속 — 독립 PG 검증과 키 제한

기능33을 기다리는 동안 공개 문서용 `test_gck`·`test_gsk`로 실제 Toss 테스트 승인·paymentKey 조회·부분/전액 취소와 같은 멱등키 재요청을 독립 검증했다. 저장소 밖 임시 페이지에서 사용자가 카드 인증했고 기존 백엔드 클라이언트를 호출했다. 실제 PG 관측과 전용 DB 회귀는 [작업 기록](../../work-log/2026-11-03-toss-independent-validation.md)에 구분해 남긴다. 실제 설정 원본부터 선점·prepare·예약 확정까지 연결한 결과는 아니다.

`gsk`는 [공식 orderId 조회 API](https://docs.tosspayments.com/reference#orderid로-결제-조회)를 지원하지 않는다. 이번 실제 호출도 `404 NOT_FOUND_MERCHANT`였으며 이 API에는 API 개별 연동 `sk`가 필요하다. 현재 공통 재확인은 paymentKey가 없으면 orderId로 조회하므로 두 키 종류를 전체 복구 경로에서 동등하게 취급하면 안 된다. 아래 환경변수 안내의 키 종류별 지원 API 확인에 이 제한을 포함한다.

## 2026-11-03 현재 계약

기준은 [백엔드 dev 5db45f0](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/5db45f057fb593a71e6d28b787ba65ceff1f7375)다. prepare·승인·재확인·환불 실행과 예약 취소 정산은 dev에 반영됐다. 아래 날짜별 미구현·Draft·미머지 표시는 당시 기록으로 보존한다.

**기능33의 실제 예약금 설정 공급자는 아직 없다.** 기본 공개 실행은 기존 무료 즉시확정·일반 선점이며, 일반 선점을 prepare로 유료 전환하면 `409 PAYMENT_MISMATCH`다. 임의 금액·정책으로 원본을 보충하지 않는다. 설정 저장·API·공급자는 기능33 담당 범위로 유지한다.

| 흐름 | 현재 요청·응답과 화면 처리 |
| --- | --- |
| 선점 | `POST /api/user/reservations/holds`는 `X-Member-Id`와 기존 생성 본문으로 201을 반환한다. 본인 `GET`은 최초 `expiresAt`을 유지하고 `serverTime`·`remainingSeconds`를 제공한다. `DELETE` 성공·반복 해제는 204다. |
| 결제 준비 | `POST /api/user/payments/prepare`, 본문은 `holdId`다. 저장된 유효 유료 선점만 신규 201·동일 READY 재사용 200이며 주문·금액·원래 5분을 유지한다. |
| 승인·재확인 | `POST /api/user/payments/confirm`에 prepare의 `orderId`·`amount`와 결제창 인증 후 받은 `paymentKey`를 보낸다. 서버가 검증한 DONE만 예약을 확정한다. 결제 상세 GET과 본인 `POST /api/user/payments/{paymentId}/sync`로 결과를 확인한다. |
| 만료·반환 | 신규 준비·승인은 최초 기한 안에서만 시작한다. 승인 진행·결과 불명은 0초와 PENDING_PAYMENT가 공존하므로 실패 처리·자리 반환·새 결제를 시작하지 않는다. 확인된 실패·취소 또는 미승인 만료 뒤 반환된 자리를 재배정한다. |
| 환불 예상 | 본인 `GET /api/user/reservations/{reservationId}/refund-preview`의 `refundableAmount`는 현재 추가 환불 예상액이다. 조회 성공을 환불 실행으로 해석하지 않는다. |
| 돈만 환불 | 본인 `POST /api/user/payments/{paymentId}/cancel`은 필수 `Idempotency-Key`·사유와 선택 양수 금액을 받는다. 돈 환불만으로 예약을 취소하지 않는다. 실행·취소 계약은 [기능60의 현재 계약](feature-60-refund-execution.md#2026-11-03-현재-계약)을 따른다. |

시각은 오프셋을 포함한 같은 시간축으로 비교한다. 남은 초는 내림한 값이므로 만료 직전에도 0일 수 있다. 화면의 신규 결제 버튼은 0초에 차단하되, 이미 시작한 승인 결과는 별도로 확인한다. 재조회·prepare 재사용으로 기한을 연장하지 않는다.

### 확인한 프런트 호출부와 남은 연결

[프런트 dev 015f333](https://github.com/Techeer-2026-2-E/catchtable-frontend/commit/015f333aa2b2d4230560d69013136190b5ea2c87)의 [reservationApi](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/015f333aa2b2d4230560d69013136190b5ea2c87/src/features/reservation/api/reservationApi.ts)는 즉시확정 생성·조회·본문 없는 취소를 제공한다. 예약 상태 타입에는 PENDING_PAYMENT·EXPIRED가 반영돼 있다. 확인한 예약 API·화면에는 선점·prepare·confirm·환불 예상/실행·타이머 연결이 없다.

고객과 [점주 취소 호출](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/015f333aa2b2d4230560d69013136190b5ea2c87/src/features/owner-reservation/api/ownerReservationApi.ts)은 환불용 멱등키를 보내지 않는다. [공통 클라이언트](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/015f333aa2b2d4230560d69013136190b5ea2c87/src/shared/lib/axios.ts)는 회원 헤더만 추가한다. 양수 환불이 필요한 예약 취소는 키를 연결하기 전까지 기존 409 보호가 유지된다. 무료 취소 계약은 유지한다.

이번에는 전용 로컬 PostgreSQL16·fake/loopback과 실제 로컬 HTTP로 백엔드 계약을 확인했다. 프런트 소스는 읽기만 했으며 화면·실제 Toss·공유 DB·배포는 검증하지 않았다. 명령·결과·남은 범위는 [작업 기록](../../work-log/2026-11-03-phase2-local-verification.md)을 따른다.

## 2026-10-30 테스트 결제 환경 준비

관련: [환경 안내 #225](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/225), [공유 DB 점검 #224](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/224), [상위 #65](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/65).

예약 측 스냅샷·prepare·승인/재확인 코드는 dev에 머지됐다. 아래 과거의 미머지·계약 대기 표시는 당시 기록이다. 실제 기능33 설정 공급자는 현재 dev에 없으며, 기본 실행은 사용자가 정한 무료 예약·일반 선점을 유지한다. 테스트용 원본 공급자로 검증한 것을 실제 매장 설정 연결로 표시하지 않는다.

### 서버 환경변수

- `TOSS_SECRET_KEY`: 결제 인증에 사용한 클라이언트 키와 같은 상점/환경의 테스트 시크릿 키. `test_sk_`·`test_gsk_` 등 키 종류별 지원 API와 짝을 확인하고 테스트에는 테스트 키만 사용한다. 시크릿 키는 프런트·URL·로그·Git에 넣지 않는다.
- `TOSS_BASE_URL`: 실제 테스트 PG 검증에서는 `https://api.tosspayments.com`. 테스트키가 테스트 환경을 구분하며 별도 테스트 도메인을 만드는 방식이 아니다.
- `DB_HOST`·`DB_PORT`·`DB_NAME`·`DB_USERNAME`·`DB_PASSWORD`: 보존할 데이터가 없는 전용 테스트 DB. 공유 DB를 통합 테스트 대상으로 연결하지 않는다.

[.env.example](../../.env.example)에 서버가 이미 사용하는 Toss 변수 이름만 추가했다. `.env`는 Compose가 읽으며 Java 앱에 자동 주입되지 않는다. 서버 실행 프로세스에도 별도로 환경변수를 전달해야 한다. 실제 값이 든 파일은 로컬에만 보관한다.

현재 시크릿 키 기본값은 빈 문자열이며 이때 자동 결제 재확인 스케줄러는 비활성이다. 키를 설정하면 자동 재확인도 실행될 수 있으므로 기존 결제 원장이 없는 전용 테스트 DB를 사용한다. 키가 비어 있는 상태의 로컬 빌드 성공을 Toss 인증 성공으로 해석하지 않는다.

### 실제 승인까지 필요한 조건

1. 공유 DB 적용 여부 확인은 앱을 기동하기 전에 읽기 전용 이력 점검으로 진행한다. 앱 시작은 기본 Flyway를 실행하므로 별도 단계다.
2. 실제 기능33 원본이 연결되면 유료 설정으로 선점을 생성한다. 현재 원본 없는 공개 선점에 임의 금액을 넣어 유료 결제로 바꾸지 않는다.
3. 유효한 유료 선점으로 `/api/user/payments/prepare`를 호출한다. 같은 READY 재요청은 기존 주문·금액·만료시각을 유지한다.
4. 준비 응답의 주문·금액으로 Toss 테스트 결제창에서 인증한다. 서버의 시크릿 키만으로 `paymentKey`를 새로 만드는 단계가 아니다. 클라이언트에는 짝인 클라이언트 키만 사용한다.
5. 인증 후 받은 `paymentKey`와 원래 `orderId`·`amount`를 `/api/user/payments/confirm`에 전달한다. 서버가 확인한 DONE만 예약 확정으로 처리한다.
6. 승인·실패·결과 불명/재확인·같은 요청 재시도를 확인한다. 환불 검증은 별도 [기능60 계약](feature-60-refund-execution.md)을 따른다.

테스트키/실제 설정이 준비되기 전에는 기존 fake PG 통합 테스트까지만 검증할 수 있다. 실제 승인·취소·프런트 화면·배포 완료로 기록하지 않는다.

근거: [Toss 키 종류](https://docs.tosspayments.com/reference/using-api/api-keys), [API 인증](https://docs.tosspayments.com/reference/using-api/authorization), [결제창 인증 후 승인](https://docs.tosspayments.com/guides/v2/payment-window/integration), 현재 `application.yml`·`TossPaymentsConfig`·`PaymentReconcileScheduler`.

## 2026-10-29 후속 — 예약금 원본 소비와 유료 선점 생성 준비

관련: [소스 이슈 #201](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/201), [소스 PR #203](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/203), [문서 이슈 #202](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/202), [기능10 정본](https://app.notion.com/p/3d548d76fa32819386a3e858c26b2c1b). 소스는 dev 대상 일반 PR·미머지이며 dev 제공·배포 완료를 뜻하지 않는다. 기존 기능 소스 PR들도 Ready for review로 전환했고, 아래 과거 Draft 표시는 전환 전 기록이다.

### 현재 기본 실행과 설정 공급 연결 후의 동작

**기능33의 실제 설정 공급자는 아직 없다.** 사용자 결정에 따라 공급자가 없는 기본 실행은 기존 무료 즉시확정과 일반 선점 API를 유지한다. 실제 매장이 유료라고 추정하거나 임의 금액·환불 정책을 저장하지 않는다. 준혁 담당 매장 설정·DB·설정 API와 프런트 코드는 이 작업에서 구현하지 않았다.

예약 측은 `ReservationDepositTermsReader`가 신뢰된 원본을 제공할 때 기존 매장 공유 잠금과 테이블 배정 안에서 처리한다. 요청 본문에 예약금 사용 여부·금액·환불 정책을 추가해도 원본을 바꿀 수 없다. 기존 요청/응답 DTO와 회원 식별 계약도 유지한다.

| 서버 원본 상태 | 즉시확정 `POST /api/user/reservations` | 선점 `POST /api/user/reservations/holds` |
| --- | --- | --- |
| 공급자 미연결 | 기존 무료 예약 확정, 목 고객1·201·CONFIRMED | 기존 일반 선점, X-Member-Id·201·PENDING_PAYMENT, 금액/정책 미확인 |
| 공급자가 명시한 무료 | 기존 무료 예약 확정 | 기존 일반 선점 유지, 유료 스냅샷을 만들지 않음 |
| 유효 유료 원본 | 409 `RESERVATION_PAYMENT_REQUIRED`, 예약·선점·주문·SSE 생성 없음 | 201, 양수 최초 금액·정책과 원래5분을 원자적으로 저장 |
| 연결된 공급자의 null·오류·잘못된 원본 | 409 `RESERVATION_DEPOSIT_TERMS_UNAVAILABLE` | 같은409, 무료나 임의 금액으로 대체하지 않음 |

유료 즉시확정 거절 메시지는 “예약금 결제가 필요합니다. 선점 생성 → 결제 준비 → 승인 경로를 이용해 주세요.”다. 이 요청을 자동으로 선점으로 바꾸지 않으며 만료 선점 정리도 수행하지 않는다. 기존 입력·매장/회원 조회·예약 가능 시간 검사에 따른 오류는 유지한다.

유료 흐름은 `선점 생성 → prepare → 결제 승인 → 예약 확정`이다. 생성만으로 결제 주문이나 PG 요청을 만들지 않는다. prepare의 신규201/READY 재사용200, 최초 금액/만료 보존과 진행·불명·완료409는 아래 기존 계약을 따른다. 원본이 없는 일반 선점은 prepare로 유료 전환되지 않는다.

### 원본 공급자가 지켜야 할 계약

`read(Store lockedStore)`는 이미 FOR SHARE로 잠긴 매장의 원본을 같은 트랜잭션에서 읽는다. 설정 쓰기도 같은 매장 잠금과 직렬화해야 한다. 외부 통신과 상태 변경은 하지 않는다. 유료 조건은 양수 금액과 기존 FLEXIBLE/STANDARD/STRICT 정책, 명시적 무료 조건은0원·정책null이다. 이는 예약 측 소비 형식이며 실제 기능33 저장 필드를 정한 것이 아니다.

최초 스냅샷은 생성 뒤 설정이 바뀌어도 유지한다. 금액은 예약 건당 값이며 인원수를 곱하지 않는다. 공급자가 등록되어 있다면 조회 실패·잘못된 원본을 공급자 미연결 상태로 바꾸지 않는다.

### 검증과 남은 범위

테스트 전용 공급자로 공개 홀드 API부터 prepare·승인·예약 변경·부분 환불·고객/점주 취소를 검증했다. 신규2클래스37개와 관련14클래스280개가 통과했고, 새 전용 PostgreSQL16 빈 DB의 `./gradlew clean build --no-daemon`은 **68클래스758개·실패/오류/건너뜀0** 및 bootJar 성공이다. 실행별 결과는 중복되므로 합산하지 않는다. 최초 고정ID fixture SQL과 Timestamp 비교 단언 실패를 수정하고 전체 결과를 재확인했다.

검증한 앱·테스트 커밋은 `c76174034f1c4dcfcd1df6eb579e9580c088f353`이며 최종 소스 head는 `647aaa748e63c43d083c0cf84f4beac063cb5fc2`다. 이후 변경은 work-log뿐이며 검증한 입력333개가 동일하다. [작업 기록](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/647aaa748e63c43d083c0cf84f4beac063cb5fc2/work-log/201-paid-hold-consumer.md)에 범위·명령·검증 근거를 남겼다. 테스트용 공급자가 운영 JAR에 포함되지 않음을 확인했고, [정확한 소스 head CI](https://github.com/Techeer-2026-2-E/catchtable-backend/actions/runs/40841773519)는 SUCCESS다. 이 문서 PR CI는 별도로 확인한다.

실제 매장 설정 공급 연결과 그 원본으로의 전체 흐름 확인, 공유 V20 적용 이력·적용 방식, 실제 Toss·프런트/JWT·배포는 남아 있다. 기존25개 migration을 유지했고 V20 없는 populated V22 업그레이드 차단을 우회하지 않았다. 이번 테스트용 원본 소비 검증을 실제 기능33 연동 완료로 표시하지 않는다.

## 2026-10-29 현재 계약 — 저장된 유료 선점의 결제 준비

- 문서 이슈: [#196](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/196), 기능 이슈: [#195](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/195), 상위 [#65](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/65)
- 정본: [기능10](https://app.notion.com/p/3d548d76fa32819386a3e858c26b2c1b), [prepare API](https://app.notion.com/p/0ba48d76fa328309ab3a018b1b5fed0f), [confirm API](https://app.notion.com/p/39b48d76fa328319a4a181bc187e8970)
- 문서 기준 dev: `9da5d70d0afa296dad25fc689413c04c76a89272`. 해당 dev 문서의 이전 기록을 보존하고 준비 API의 현행 후보 계약을 추가했다.
- 구현 후보: [Draft PR #198](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/198), head `f81bcaa95de0244d76ff4a2d40e9d89165d06c55`. 검증한 앱·테스트 기준은 `3080466a18aa18d6f7fb334771b80273b6731c1b`이며 이후 커밋은 work-log만 추가·정정해 앱·테스트·빌드 입력 트리는 같다. 소스는 **dev 대상 Draft·미머지**다. 문서 머지는 dev의 API 제공·소스 머지·배포 완료를 뜻하지 않는다. [해당 소스 head CI](https://github.com/Techeer-2026-2-E/catchtable-backend/actions/runs/40826793631)는 SUCCESS다.

### 대상과 선행 조건

`POST /api/user/payments/prepare`는 신뢰할 수 있는 서버 경로가 이미 저장한 유료 선점만 대상으로 한다. 양수 `depositAmountSnapshot`, 유효한 `refundPolicySnapshot`, 미입장 `PENDING_PAYMENT`, 원래 `requestedAt + 5분` 만료시각과 그 시각 전이라는 조건이 필요하다. 기능33의 매장 설정과 실제 유료 선점 공개 생성은 연결되지 않았다. 현재 공개 무료 선점은 스냅샷이 없으므로 prepare로 유료 전환되지 않는다. 현재 매장 설정이나 임의 기본 금액·정책으로 과거 원본을 채우지 않는다. 아래 10000원은 예시이며 기본값이 아니다.

요청은 `Content-Type: application/json`, 숫자 `X-Member-Id`와 CUSTOMER 회원으로 처리한다. JWT 연동 완료를 뜻하지 않는다. 본인 선점만 허용하고 다른 고객 선점은 없는 선점과 같은 404다.

```http
POST /api/user/payments/prepare
Content-Type: application/json
X-Member-Id: 101

{"holdId":202}
```

`holdId`는 양수 정수이며 현재 모델에서 `reservationId`와 같은 값이다. 본문에는 이 필드만 정의되어 있다. 금액·정책·orderId·expiresAt·회원 정보를 추가하더라도 기존 Jackson 규칙으로 무시되어 서버 원본을 덮어쓰지 못한다. 인원수로 금액을 곱하지 않는다.

### 성공과 재요청

새 주문은 **201**, 같은 유효 선점의 기존 READY 재사용은 **200**이다. 응답은 같은 최상위 형식이며 `payment` 래퍼가 없다.

```json
{
  "paymentId": 303,
  "reservationId": 202,
  "holdId": 202,
  "orderId": "ct-00000000-0000-4000-8000-000000000000",
  "orderName": "예약금",
  "amount": 10000,
  "status": "READY",
  "expiresAt": "2030-01-20T03:04:00Z",
  "serverTime": "2030-01-20T12:00:00+09:00",
  "remainingSeconds": 240
}
```

서버는 64자 이내의 유일한 orderId(`ct-` + UUID, 39자), 100자 이내 주문명, 최초 스냅샷 금액을 저장한다. 준비 응답의 reservationId/holdId는 같은 선점 ID다. 승인 전 reservationId를 null로 내리는 기존 결제 조회의 PaymentResponse와 준비 DTO를 혼동하지 않는다.

재요청·동시 요청은 같은 READY의 paymentId·orderId·주문명·최초 금액·원래 만료시각을 그대로 반환한다. 새 주문이나 최초 이력을 추가하지 않고 결제/예약 행도 갱신하지 않는다. 새 주문의 최초 이력은 `READY → READY`, `USER`, `결제 준비` 1건이다. 준비는 SSE와 외부 PG 호출을 만들지 않는다.

expiresAt/serverTime은 오프셋이 포함된 같은 시간축으로 비교한다. DB에서 읽은 expiresAt은 예시처럼 UTC일 수 있다. remainingSeconds는 서버 시각 기준 남은 초를 내림하고 0 이상으로 제한한다. 만료 1µs 전에는 0초와 READY가 반환될 수 있지만 원래 만료 정각부터 신규·재사용 모두 거절된다. 조회나 준비로 5분을 연장하지 않는다.

### 충돌과 오류

| HTTP / code | 의미와 프런트 처리 |
| --- | --- |
| 400 `INVALID_INPUT` | holdId 누락·null·0·음수·잘못된 JSON/타입 |
| 401 `UNAUTHORIZED` | X-Member-Id 누락·잘못된 숫자 |
| 403 `FORBIDDEN_MEMBER_TYPE` | CUSTOMER가 아닌 회원 |
| 404 `MEMBER_NOT_FOUND` | 존재하지 않는 회원 |
| 404 `RESERVATION_NOT_FOUND` | 없는 선점 또는 다른 고객의 선점 |
| 409 `PAYMENT_MISMATCH` | 무료/누락/잘못된 스냅샷·바뀐 5분 원본·회원/금액/승인 전 바인딩이 맞지 않는 READY·여러 결제 행. 서버가 원본을 추정하거나 복구하지 않음 |
| 409 `INVALID_PAYMENT_STATUS` | 만료·미래 요청시각·입장·PENDING_PAYMENT 이외 예약 또는 기존 FAILED/CANCELED. 새 재결제 정책 없음 |
| 409 `PAYMENT_STATUS_CHECK_REQUIRED` | 승인 시작·격리·TIMEOUT·DONE·PARTIAL_REFUNDED·REFUNDED. **기존 결제 상태를 조회**하고 새 주문·추가 결제를 만들지 않음 |
| 409 `REFUND_DATA_NOT_READY` | 기존 환불 동결. 동결을 풀거나 새 주문을 만들지 않음 |

승인 진행·결과 불명·완료의 409 메시지는 “진행하거나 완료한 결제가 있습니다. 기존 결제 상태를 조회해 주세요.”다. 알고 있는 paymentId로 `GET /api/user/payments/{paymentId}`를 확인한다. ID를 잃었다면 `GET /api/user/payments`로 조회하며, 결과 불명에 대한 기존 `POST /api/user/payments/{paymentId}/sync`와 재확인 계약을 따른다. prepare는 기존 승인 키·상태·격리 정보를 지우거나 PG를 재호출하지 않는다. 여러 모순된 결제 행은 우선 PAYMENT_MISMATCH로 거절한다.

### 승인·재확인·환불과의 연결

prepare가 반환한 orderId/amount로 기존 `POST /api/user/payments/confirm`을 호출한다. 승인 시작은 원래 5분 안에 영속 저장하고 외부 PG 호출은 바깥 트랜잭션과 행 잠금 없이 진행한다. 같은 요청의 검증된 DONE만 원래 테이블·시간을 한 번 확정한다. 유효한 시작 기록이 있으면 최초 만료 뒤의 같은 DONE도 가능하다. READY/TIMEOUT/FAILED만으로 예약을 확정하지 않고 종료 예약을 되살리지 않는다. 알림은 기존 커밋 후 계약을 유지한다.

이 통합 후보는 기존 [PR #192](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/192)의 승인·재확인·환불 보호를 정상 merge했다. 최초 유효 환불 요청과 한도 저장·환불 중 변경 동결이 승인된 [#188](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/188) 이후의 계약을 따른다. 준비 API가 돈만 환불하는 경로와 예약 취소를 합치지는 않는다. [기능60](feature-60-refund-execution.md)·[기능61](feature-61-refund-preview.md)와 각각의 소스 상태를 확인한다. 아래의 이전 4B 보류 기록은 당시 상태다.

### 검증과 남은 연결

전용 PostgreSQL 16, 기본 max_connections=100, Java 21에서 새 prepare54개와 관련 회귀424개가 통과했다. 새 빈 DB의 최종 `./gradlew clean build --no-daemon`은 **66클래스 708개, 실패/오류/건너뜀0**, bootJar 생성 성공이다. 실행별 중복 수나 과거 #192의 628개를 더한 값이 아니다. [작업 기록](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/f81bcaa95de0244d76ff4a2d40e9d89165d06c55/work-log/195-payment-prepare-snapshot.md), [구현](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/f81bcaa95de0244d76ff4a2d40e9d89165d06c55/src/main/java/com/catchtable/payment/service/PaymentPrepareService.java), [DTO](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/f81bcaa95de0244d76ff4a2d40e9d89165d06c55/src/main/java/com/catchtable/payment/dto/PaymentPrepareResponse.java)를 기준으로 한다. 소스 게시와 정확한 head의 CI 결과는 별도 증거다.

금액 위변조 무효, READY 원본 재사용, 동시 prepare1건, 정확한 만료 경계, 승인/만료 경합, 준비→기존 confirm DONE→환불/취소를 검증했다. 마지막 흐름은 **신뢰된 저장 유료 fixture부터의 fake 검증**이며 실제 유료 선점 생성부터의 E2E가 아니다. 실제 Toss·프런트 화면/코드·JWT·배포는 검증하지 않았다. 이 문서의 링크·계약·diff 검사와 문서 PR CI는 소스 PR 검증을 대신하지 않는다.

기능33 설정·실제 유료 생성 연결과 공유 V20 적용 이력·rollout은 남아 있다. 25개 기존 마이그레이션을 그대로 유지했다. V20 없는 populated V22 DB는 예상대로 Flyway 업그레이드가 차단되며 빈 DB 성공으로 이를 해결했다고 표시하지 않는다. repair/rename/outOfOrder/ignore를 적용하지 않는다. 기능 소스의 Draft 게시·정확한 head CI·머지와 문서 PR은 별개이며 #195/#65를 이 문서만으로 닫지 않는다.

---

## 이전 계약·검증 기록

다음은 기준 dev 문서의 기록을 그대로 보존한 것이다. 아래 “현재/미구현/결정 대기” 및 과거 테스트 수는 각 기록 당시의 상태이며, 준비의 현행 후보 계약은 위 절을 따른다.


- 확인일: 2026-10-27
- 문서 작업 이슈: [#122](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/122)
- 명세: [기능10](https://app.notion.com/3d548d76fa32819386a3e858c26b2c1b)
- 관련: [기존 기능 이슈 #65](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/65)
- 구현 기준: [백엔드 dev@61aaf74](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/61aaf744eab5fbfb8024e1c2fe83b915124c4f41)
- 대조한 코드: [백엔드](../../src/main/java/com/catchtable/reservation/controller/ReservationController.java), [프런트 초안 e47b63b](https://github.com/Techeer-2026-2-E/catchtable-frontend/blob/e47b63b2c546dd5ff3d3b327b0299c5453b3342d/src/pages/reservation/ReservationPage.tsx)

## 목적과 현재 범위

프런트의 예약금 화면은 목업 결제 흐름이며, 백엔드에는 결제 준비·승인 API와 공통 결제 모델이 없다. 이번 문서는 구현 예정 계약과 현재 호출 가능한 무료 예약·선점을 구분한다.

## 연동 계약과 확인 사항

- 예약금은 인원과 무관한 예약 건당 고정 금액이다. 프런트의 depositPerPerson × partySize 계산을 서버가 준비한 금액 기준으로 맞춰야 한다.
- 무료 예약은 POST /api/user/reservations로 즉시 확정한다. 유효한 선점에서 결제를 시작하고 서버가 성공을 재확인한 경우의 유료 확정은 공통 결제 계약 후 연결한다.
- POST /api/user/payments/prepare 및 /confirm은 예정 API다. 현재 호출 가능한 구현으로 표시하지 않는다.
- 프런트의 임시 paymentKey와 테스트용 결제창은 실제 Toss 승인 결과가 아니다. 서버가 검증한 주문·금액·성공 결과를 사용해야 한다.
- 금액과 환불 정책 종류는 최초 예약 스냅샷을 사용한다. 인원 변경을 이유로 예약금을 다시 곱하거나 차액 결제를 만들지 않는다.

## 남은 연결

예약금 설정은 기능33 담당, 결제 상태·멱등성·결과 재확인은 윤서 담당 기능58·62·63과 맞춘 뒤 연결한다. 실제 승인과 취소 실행, 공통 모델·상태명은 이 문서에서 새로 정하지 않는다.

## 2026-10-29 재확인 후속 검토 메모

기준 dev `7da9c1db77dac1327b565e8d1f36bd3961ea57c6`에는 아래 재확인·예약 정산 후속이 아직 없다. 공통 [PR #179](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/179)의 제안과 별도 [기능10 수정 #180](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/180)의 로컬 후보를 함께 검토할 때 사용하는 메모다. 기존 [PR #145](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/145)도 Draft·미머지이며 이 문서 반영이 API 공개·연동 완료를 뜻하지 않는다.

재확인에서도 최초 승인 연결의 회원·주문·키·금액과 최초 예약 스냅샷을 검사한다. 불일치는 `409 PAYMENT_MISMATCH`이며 진행 중인 자리와 연결을 유지한다. 이미 확정한 뒤 취소·완료·노쇼가 된 예약은 재확인으로 변경하지 않는다. 확정된 적 없는 CANCELLED/EXPIRED의 늦은 승인은 예약을 되살리지 않고 공통 후보의 `refundRequired` 대상으로 남긴다. 같은 원래 키 DONE의 늦은 확정과 커밋 후 알림1회 계약은 유지한다.

confirm은 기존 `PaymentResponse` 형식이고, 공통 후보의 sync·상세는 같은 최상위 결제 필드에 `refunds` 배열이 추가된다. `refundRequired`는 실제 환불 실행 결과가 아니다. 기능33 설정/prepare, 사용자4B의 양수 환불 실행, 공유 V20 적용 전략, 실제 Toss·프런트/JWT·배포는 별도 범위다. 이 문서 후보는 링크·기준 소스·Markdown·diff만 검사하며 앱 테스트 증거는 별도 소스 후보와 구분한다.

## 문서 검증

컨트롤러·DTO·서비스와 명시한 프런트 소스를 대조했고 상대 링크와 git diff --check를 확인했다. 문서만 변경하므로 앱 테스트를 새로 실행한 것으로 보고하지 않는다. 프런트 저장소 수정·화면 실행·Toss 실행·배포 검증은 포함하지 않는다.

## 2026-10-29 후속 — 공통 승인 서비스와 남은 연결

앞선 날짜의 기록은 보존한다. 이번 기준은 dev `555e0aabd243b52e5007e55460d2aae398952f27`이다. 공통 기능58 [PR #144](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/144)·기능62 [PR #153](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/153)은 반영되어 [결제 모델](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/555e0aabd243b52e5007e55460d2aae398952f27/src/main/java/com/catchtable/payment/entity/Payment.java)·[승인 서비스](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/555e0aabd243b52e5007e55460d2aae398952f27/src/main/java/com/catchtable/payment/service/PaymentApprovalService.java)가 있다. 과거의 “공통 결제 모델이 없다”는 현재 dev 설명으로 사용하지 않는다.

[현재 결제 컨트롤러](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/555e0aabd243b52e5007e55460d2aae398952f27/src/main/java/com/catchtable/payment/controller/UserPaymentController.java)는 목록·상세만 제공한다. `POST /api/user/payments/prepare`·`/confirm`과 승인→예약 확정 연결은 이 dev 및 공개 기능10 [Draft PR #145](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/145)의 완료 기능이 아니다. [#65](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/65)는 스냅샷 저장 경계만으로 닫지 않는다.

- 준비 금액은 기능33 담당의 예약금 사용 여부·건당 고정 금액·환불 정책 계약이 먼저 필요하다. 매장 필드나 인원당 기본 금액을 임의로 만들지 않는다.
- `PaymentApprovalService.approve(memberId, orderId, paymentKey, amount)`는 바깥 트랜잭션 없이 호출한다. Toss 4xx는 `200`의 `FAILED` 결제를 반환할 수 있다. `READY`도 확정 성공이 아니며, 서버가 검증한 `DONE`일 때만 확정 대상으로 판단한다.
- 승인 시작 전 `READY`는 최초5분을 유지하고 준비·조회로 연장하지 않는다. 승인 진행·결과 불명에는 자리를 보존해야 한다. 현재 dev의 만료 작업·가용 조회·명시적 해제는 이 경계와 미연결이다. 프런트가 새로고침이나 남은 시간0만으로 외부 승인 실패·자리 반환을 확정하면 안 된다.
- 유효기간 안 승인 시작 후 최초 만료시각을 넘겨 도착한 `DONE`을 바로 확정할지는 사용자 결정 대기다. 공통 서비스가 있다는 이유로 임의 확정하지 않는다.
- 스냅샷 V20은 미머지 Draft에 있고 dev는 V21·V22까지 진행되었다. 영속 DB의 V20 이력 및 안전한 적용 순서 확인 전 PR #145를 적용 가능한 상태로 표시하지 않는다.
- [기능63 #142](https://github.com/Techeer-2026-2-E/catchtable-backend/issues/142)의 재확인·웹훅·자동 보정은 별도 담당 범위다. 이번 문서는 예약금 설정·실행 endpoint·프런트 코드·실제 Toss·배포를 구현하지 않는다.

검증은 위 커밋의 코드·기존 계약·링크·Markdown·`git diff --check` 대조다. 문서 변경으로 앱 테스트나 화면 연동을 새로 확인한 것으로 보고하지 않는다.

## 2026-10-29 실제 결정 반영 — 유효 선점에서 시작한 승인 확정

앞선 “결정 대기·미구현”은 당시 기록으로 보존한다. 이 절은 dev `7d320491a6ed9107ac3149ed8cfaa1bb1dad45bb`와 기능10 [후속 소스 c3f9710](https://github.com/Techeer-2026-2-E/catchtable-backend/commit/c3f971013ae5cfbb7072bb3b3d8691ebe5d3b939)의 검토 계약이며, 기능 [Draft PR #145](https://github.com/Techeer-2026-2-E/catchtable-backend/pull/145)는 배포·upgrade 완료가 아니다.

- 구현 경로는 `POST /api/user/payments/confirm`이다. `X-Member-Id`와 JSON `{"orderId":"준비된 주문","paymentKey":"동일 결제 키","amount":10000}`를 보낸다. 반환은 기존 `PaymentResponse`이며 클라이언트가 회원·정책·actor를 본문으로 정하지 않는다. [컨트롤러](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/c3f971013ae5cfbb7072bb3b3d8691ebe5d3b939/src/main/java/com/catchtable/payment/controller/UserPaymentApprovalController.java), [요청 DTO](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/c3f971013ae5cfbb7072bb3b3d8691ebe5d3b939/src/main/java/com/catchtable/payment/dto/PaymentConfirmRequest.java)
- 기능33의 예약금 설정 원본·점주 계약이 없어 `/prepare`와 유료 생성 연결은 제공하지 않는다. 이미 저장된 올바른 주문·양수 금액·최초 정책 스냅샷만 승인 대상이다. 건당 금액을 인원수로 곱하거나 현재 매장 설정으로 보충하지 않는다. 테스트의 준비 원장 fixture를 유료 생성 전체 E2E로 보지 않는다.
- 사용자5A: 최초5분 안에 시작 시각·paymentId·orderId·paymentKey를 커밋한 뒤 외부 승인을 호출한다. 이후 서버 원장이 같은 키 `DONE`이면 원래 만료시각 뒤에도 **같은 테이블·같은 시간**을 한 번 확정한다. 확정 시각과 `RESERVATION_CONFIRMED` 알림도 한 번이며 알림은 커밋 후 전달한다. [승인 연결 서비스](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/c3f971013ae5cfbb7072bb3b3d8691ebe5d3b939/src/main/java/com/catchtable/reservation/service/ReservationPaymentService.java)
- `200 DONE`만 확정 성공이다. 공통 계약의 확정 거절은 `200 FAILED`, 결제 유효시간 만료 확인은 `200 CANCELED`이며 예약을 확정하지 않고 기존 해제 경로로 즉시 반환한다. `READY`·`TIMEOUT`·진행/결과 불명은 `409 PAYMENT_RECONCILIATION_REQUIRED`로 자리를 보존한다. 입력400·회원 식별401·남의 주문404·주문/금액/키 불일치409도 성공으로 처리하지 않는다.
- 같은 최초 요청만 재시도하며 키·주문·금액을 바꾸지 않는다. 최초 시작부터15일 이상 남은 READY/TIMEOUT은 외부 재승인 없이409로 보존한다. 이미 같은 키 DONE이 저장됐으면 외부 재호출 없이 확정할 수 있다. [Toss 멱등키 유효기간](https://docs.tosspayments.com/reference/using-api/authorization)과 공통 기능142의 재확인 경계를 따른다.
- 승인 전 READY는 원래5분이며 준비·조회로 연장하지 않는다. 진행 중 `remainingSeconds=0`이어도 PENDING_PAYMENT는 실패·해제를 뜻하지 않는다. 과거 raw pending의 불명/승인 원장은 시각·키를 추정하지 않는 격리 표식으로 보존한다. 만료·수량·설정 충돌·명시적 해제 모두 같은 자리 보호를 적용한다. 세부 화면 처리는 [기능54](feature-54-hold-countdown.md)·[기능55](feature-55-hold-release.md)·[기능56](feature-56-hold-expiry-rebooking.md)을 따른다.
- 실제 답변2A/3A/4B에 따라 돈만 환불하는 경로와 예약 취소를 구분하며 양수 취소 환불의 client Idempotency-Key는 미래 계약이다. 최초 요청시각/한도 저장·환불 중 변경 동결이 합의되기 전 양수 환불 endpoint·PG 기반 예약 취소는 보류한다. [기능60](feature-60-refund-execution.md)·[기능61](feature-61-refund-preview.md)의 기존 차단을 유지한다.

V20은 공유 적용 이력이 미확인이므로 원본을 보존했고 V23은 적용 전략 자리로 남겼다. V24의 새 승인 보호를 빈 DB에서 검증해도 V20 없는 populated V22 DB의 upgrade 차단은 해결되지 않는다. 복구·웹훅·예약금 설정·실제 Toss·프런트/JWT·배포는 별도 범위다. 이 문서 변경 자체는 소스·링크·Markdown·diff만 검증하며 앱 테스트/실제 CI 완료 증거를 대신하지 않는다.

## 2026-10-29 후속 — 기능63 결과 재확인

앞선 기록은 보존한다. 앞선 "최초 만료시각 뒤 DONE 확정" 결정 대기는 work-log 65의 결정 5A대로 같은 최초 승인 시도의 보호가 있으면 확정한다. [기능63 결과 재확인](feature-58-payment-status.md#결과-재확인-기능63)이 `sync`·웹훅·자동 재확인으로 `TIMEOUT`·승인 진행 건을 Toss 조회 결과로 확정·반환하고, 보호 없는 늦은 승인은 확정 없이 `refundRequired`로 표시한다. 예약금 설정·prepare·실제 Toss·프런트는 여전히 범위 밖이다.
