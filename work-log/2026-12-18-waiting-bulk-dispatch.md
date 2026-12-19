# 웨이팅 번호 묶음 발급 (고도화 W2)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 W2(결정 12·13). 이슈·PR 없음(로컬 커밋까지).
- 기준 브랜치·커밋·환경: `origin/dev` `14efb12`에서 만든 작업 트리. 로컬 PostgreSQL 테스트 DB `catchtable_test_b`(포트 55432), Redis 56392.

## 배경과 목표

대기표(202)를 받은 접수는 `WaitingDispatch.tick()`이 25ms마다 매장+날짜 레인 하나에서 최대 `waiting.dispatch.quantum`(기본 16)건을 잡아 `ReceiptRegistration.complete`의 트랜잭션 하나로 번호를 발급한다. 장부 갱신은 `unnest` UPDATE 한 문장이지만 waiting 행은 `WaitingService.registerNumber`가 건마다 JPA `save` + 이력 INSERT + `WAITING_CHANGED` 발행을 한다. 묶음이 커질수록 왕복이 건수만큼 늘어 묶음 크기를 키워도 처리량이 오르지 않는다.

목표: waiting 행과 이력을 묶음 SQL로 쓰고, 묶음 크기(64·256)를 설정만으로 바꿀 수 있게 한다. 순서 보장, 실패 시 한 건씩 대체 경로, 이력·이벤트, 커밋 후 알림은 유지한다. 스위치 기본값은 기존 동작이다.

## 판단과 근거

- **묶음은 2건 이상일 때만.** 새로 만들 행이 1건이면(즉시 발급, 그리고 묶음 실패 뒤 `completeFirstAndReleaseRemainder`의 한 건 경로) 기존 건별 JPA 저장을 그대로 쓴다. 묶음 SQL에 결함이 있어도 대체 경로는 검증된 기존 코드로 진행한다.
- **INSERT 한 문장 + 엔티티 재조회 한 번.** `INSERT ... SELECT FROM unnest(...) WITH ORDINALITY ORDER BY n RETURNING id`로 번호를 순서대로 붙이고, 만든 행을 `findAllById`로 읽어 이력 스냅샷을 기존 `WaitingEventSnapshot.of`로 만든다. 스냅샷을 손으로 조립하지 않아 건별 경로와 이력 내용이 어긋날 여지를 없앴다(테스트로 두 경로의 행·이력 JSON이 같음을 비교).
- **이력은 기존 `WaitingEventRepository.appendBatch`(JDBC batch) 재사용.** 이벤트 키(`waiting:{id}:registered`)·종류(`REGISTERED`)·출처(`WAITING`)·actorId(회원)는 건별과 같다.
- **`WAITING_CHANGED`는 묶음당 1번 발행.** 이 이벤트의 유일한 효과는 `NotificationJobRecorder`가 매장별 대기 REFRESH 작업 1개로 합치는 것(`coalesceRefresh`)이고 알림함·알림톡 대상이 아니다. 건마다 발행해도 결과는 REFRESH 작업 1개이므로 묶음당 1번으로 같은 결과를 내면서 왕복 N-1번을 줄였다. 작업은 같은 트랜잭션에 기록되고 커밋 후 전송 스레드를 깨우는 기존 흐름 그대로다.
- **유지한 것:** 레인 advisory lock(`lockLane`), 매장 공유 잠금, 전역 등록 허가 2개(`take_waiting_registration_slot`, 행 INSERT 트리거 `guard_waiting_slot`도 같은 트랜잭션의 허가를 재사용), 장부 `bindRegistrations`의 `unnest` UPDATE, 영수증 연결 검사 트리거(`guard_waiting_registration_route`).
- **스키마 변경 없음.** 마이그레이션을 추가하지 않았다.
- **설정 이름:** 주변 `@Value("${waiting.dispatch.*}")` 규칙을 따라 `waiting.dispatch.bulk.enabled`(기본 false). `waiting.dispatch.quantum`은 원래 있던 설정이며 상한 검사가 없어 64·256 모두 그대로 쓸 수 있다.

## 실제 변경

- `ReceiptRegistration`: `waiting.dispatch.bulk.enabled` 생성자 주입. `complete`에서 기존 활성 번호가 없는 행이 2건 이상이고 스위치가 켜져 있으면 `WaitingService.registerAcceptedNumbers`로 한 번에 만든다. 그 외는 기존 루프 그대로.
- `WaitingService.registerAcceptedNumbers`: 묶음 INSERT → 엔티티 재조회(번호순) → 이력 묶음 기록 → `WAITING_CHANGED` 1회 발행 → 회원 id→waiting id 반환.
- `WaitingBatchRepository.insertWaitings`: waiting 행 묶음 INSERT 한 문장. 컬럼 기본값(version·call_count·recall_count·defer_count 0)은 엔티티 생성 직후와 같다. created_at/updated_at은 `clock_timestamp()`(Hibernate `@CreationTimestamp`도 실제 시각).
- `WaitingEventRecorder.registered`: 건별 `record(w,"REGISTERED","registered",at,member,null)`의 묶음판.
- `deploy/docker-compose.yml`: `WAITING_DISPATCH_QUANTUM`(기본 16), `WAITING_DISPATCH_BULK_ENABLED`(기본 false) 추가. 기본값은 기존 동작.
- 호출자·API·응답·상태값·SSE 이벤트 이름은 바뀌지 않는다.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 스위치 기본값이 꺼짐이고 기존과 같다 | `BulkReceiptRegistrationTest.theSwitchIsOffByDefault` + 기존 `ReceiptRegistrationTest`·`WaitingDispatch*Test` 전부 기본값으로 실행 | 통과 |
| 묶음과 건별이 같은 행·이력·점주 갱신을 남긴다 | `bulkWritesTheSameRowsHistoryAndRefreshAsRowByRow`: 같은 6건 레인을 두 모드로 발급해 번호·행 값·이력 종류·키·스냅샷 JSON·REFRESH 작업 수 비교 | 통과(번호 1..6, 이력 6건, REFRESH 1건으로 동일) |
| 연속 묶음에서 번호 끊김·중복 없음 | `consecutiveBatchesContinueNumberingWithoutGapsOrDuplicates`(10건을 4·4·2) | 통과 |
| 묶음 실패 시 롤백 후 한 건씩 순서대로 진행 | `aFailingBatchRollsBackAndFallsBackOneByOneInOrder`: 테스트 동안만 3번째 회원 INSERT를 거부하는 트리거 | 묶음 실패 시 행 0건, 대체 경로로 1번·2번이 순서대로 발급, 이력 2건 |
| 워커 전체 흐름(quantum 64, 70건 = 묶음 2개 이상) | `BulkDispatchTest`: HTTP 202 접수 70건 → `tick()`(Redis 끊김 상태, 장부로 진행) | 접수 순서대로 1..70, 행·이력 70건, 묶음 INSERT 호출 확인 |
| 전체 빌드 | `DB_NAME=catchtable_test_b REDIS_PORT=56392 ./gradlew build` | 통과(아래) |

빌드 결과: `./gradlew build` 종료코드 0, `build/test-results/test/*.xml` 집계 테스트 1,420건, 실패 0, 오류 0, 건너뜀 0.

### 참고 수치(측정 결과 아님)

D의 측정을 대신하지 않는다. 로컬 맥북 Docker PG 테스트 DB에서 임시 테스트로 1,024건 레인을 `claimPrefix`+`complete` 반복으로 순차 발급한 시간(두 번째 반복 값, 한 번 실행). 워커 주기(25ms)·HTTP·다른 매장 부하는 포함하지 않는다.

| quantum | 건별 JPA | 묶음 SQL |
| --- | --- | --- |
| 16 | 889ms (묶음당 13.9ms) | 378ms (5.9ms) |
| 64 | 663ms (41.4ms) | 175ms (10.9ms) |
| 256 | 1,107ms (276.8ms) | 119ms (29.8ms) |

건별 경로는 256에서 오히려 느려졌다(묶음당 엔티티·flush 비용 증가로 추정, 원인 미확인). 묶음 경로는 묶음이 클수록 건당 비용이 줄었다. 다만 256은 레인 잠금을 한 번에 30ms 정도 잡으므로 즉시 발급·취소 정산 대기에 미치는 영향은 D의 측정으로 확인해야 한다.

## 측정 결과 (2026-12-19, D)

- 대상: feat/hardening `0f8d83c` JAR. 스위치는 `tools/hardening-measure/switches/w2-64.env`·`w2-256.env`(`WAITING_DISPATCH_BULK_ENABLED=true`, `WAITING_DISPATCH_QUANTUM=64`·`256`), SSE 구독 20%. 조건마다 3회, 회차당 요청 10,000건.
- 원자료: 실험 폴더 `results/waiting/compare-h-0f8d83c-w2-64.md`, `compare-h-0f8d83c-w2-256.md`와 같은 이름의 `batch-*.log`. 아래 칸은 세 회차의 중앙값이고, 괄호 안은 최소~최대다.

| 지표 | 조건 | 묶음 64 | 묶음 256 |
| --- | --- | --- | --- |
| 발급 완료(초) | 1대 open1s | 16.54 (10.39~18.9) | 6.43 (5.19~6.83) |
| 발급 완료(초) | 3대 open1s | 10.94 (10.23~10.99) | 7.73 (6.58~7.93) |
| 번호 확인 p95(ms) | 1대 open1s | 22,309 (14,776~23,834) | 13,689 (13,654~13,690) |
| 번호 확인 p95(ms) | 3대 open1s | 15,226 (14,564~16,065) | 14,506 (14,333~14,828) |
| 첫 응답 p95(ms) | 1대 open1s | 869.5 (763.3~1,010) | 914.7 (874.6~983.4) |
| 첫 응답 p95(ms) | 3대 open1s | 3,169 (2,629~3,508) | 3,875 (3,048~4,047) |

- 비교 기준은 같은 JAR의 스위치 끔(`w-off`)이다. 1대 open1s에서 발급 완료 36.68초, 번호 확인 p95 38,039ms. 3대 open1s에서는 발급 완료 29.68초, 번호 확인 p95 34,128ms다. 두 크기 모두 끔보다 빠르다.
- 두 크기 모두 모든 조건에서 다음 값이 0이다: 대체 경로(D 보고), 5초 이상 발급 공백(`issue_gaps_5s`), 레인 잠금 시간 초과(`lane_wait_timeout`), 2xx 뒤 유실, 미발급, 번호 중복, 순서 역전.
- 대가: 3대 open1s 첫 응답 p95가 3.2초에서 3.9초로 늘었다. 두 크기의 범위(2,629~3,508ms와 3,048~4,047ms)가 겹쳐 차이가 확실하지는 않다.
- 미측정: 즉시 발급 지연과 취소 정산 지연. 256은 레인 잠금을 한 번에 더 오래 잡는다(위 참고 수치로 묶음당 약 30ms). 그래서 이 두 지연이 늘 수 있으나 이번 측정 지표에는 없다.

## 결정 (2026-12-19)

- W2를 켤 때 권장 묶음 크기는 256이다. `deploy/docker-compose.yml`의 W2 주석에 적었다.
- 스위치 기본값은 바꾸지 않는다(`WAITING_DISPATCH_BULK_ENABLED=false`, `WAITING_DISPATCH_QUANTUM=16`, 기존 동작).

## 남은 점과 후속 작업

- 256의 즉시 발급·취소 정산 지연은 아직 측정하지 않았다. 측정 시 `.env`에 `WAITING_DISPATCH_BULK_ENABLED=true`, `WAITING_DISPATCH_QUANTUM=256`.
- 전역 등록 허가 2개는 그대로다. 측정 후 조정한다(결정 13).
- `tools/waiting-intake-benchmark/`는 접수(HTTP 202) 측정기로 외부 기준선 측정기 사본이 필요해 이번에 바꾸거나 실행하지 않았다.
- 같은 회원의 활성 번호가 이미 있는 행과 섞인 묶음은 현재 스키마(`uk_waiting_receipt_active_member_day`, 영수증 연결 트리거)에서 만들기 어려워 묶음 테스트로 재현하지 않았다. 코드는 기존 루프와 같은 규칙(기존 번호 재사용, 인원 다르면 409)을 따른다.
