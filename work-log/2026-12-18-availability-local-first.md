# 예약 가능 시간 2단 캐시와 앱별 무효화 (고도화 R2)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 R2(결정 17). 이전 설계는 [Redis 장애 중 대체 캐시와 DB 보호](329-availability-fallback-guard.md), [조회 풀 분리](2026-12-18-availability-read-pool.md)
- 기준 브랜치·커밋·환경: 작업 브랜치 `고도화-캐시`(R1 `6c6afe7` 위), 기준 `origin/dev@14efb12`. 검증은 MacBook의 고도화 테스트 전용 PostgreSQL(`catchtable_test_c`)·Redis(56393)

## 배경과 목표

지금 앱 안의 Caffeine 사본은 Redis 없이 DB로 계산할 때만 읽고 쓴다. 평소에는 모든 조회가 Redis를 왕복한다. R2는 평소에도 로컬(1단) → Redis(2단) 순으로 읽는다.

막는 점은 무효화다. `drain()`이 `availability_cache_invalidation` 행을 읽어 Redis 표식을 바꾸고 **행을 지운다**. 앱이 여러 대면 먼저 읽은 앱만 그 변경을 보므로, 다른 앱의 로컬 사본은 무효화되지 않는다. 그래서 행을 지우지 않고 앱마다 "어디까지 읽었는지"를 기록하게 바꾼다.

완료 조건:

- 스위치를 끄면 기존 동작과 같다.
- 켜면 무효화가 커밋 뒤 계약(최대 2초)보다 충분히 빨리 두 앱의 로컬 사본에 모두 닿는다.
- Redis 표식은 변경마다 한 번만 바뀐다.
- 로컬 응답 비율 지표가 있다.

## 판단과 근거

**V55 슬롯 재사용과의 관계**: V55의 행은 (매장, 슬롯)마다 하나인 우편함이다. 같은 슬롯을 쓰는 다음 트랜잭션은 그 행을 **제자리에서 갱신**해 날짜를 합친다(32개를 넘으면 `*`). 그래서 행 번호 + 앱별 위치만으로는 맞지 않는다.

- 앱이 이미 읽은 행이 나중에 갱신되면 그 앱은 새 날짜를 못 본다.
- 갱신할 때 순번을 다시 매기면 아직 안 읽은 앱이 옛 날짜를 잃는다(합친 목록은 남지만, 읽은 뒤 바뀌는 문제는 그대로다).
- 행을 오래 두면서 계속 합치면 금방 `*`(매장 전체)가 돼 Redis 적중률이 떨어진다.

그래서 행을 두 상태로 나눴다.

- **대기 행**(`seq IS NULL`): V55 그대로 슬롯에 있고 계속 합쳐진다. 행 수 상한(매장 × 동시 쓰기)도 그대로다.
- **발행된 행**(`seq` 있음): `publish_availability_invalidations()`가 커밋된 대기 행에 순번을 주면서 `mailbox_slot`을 NULL로 바꿔 슬롯에서 뺀다. 이후 그 행은 바뀌지 않는다. 같은 매장의 다음 쓰기는 V55의 `ON CONFLICT`에 걸리지 않아 새 대기 행을 만든다.

**순번이 커밋 순서여야 한다**: 업무 트랜잭션 안에서 시퀀스를 받으면 작은 번호가 늦게 커밋될 수 있다. 그러면 "내 위치 뒤"만 읽는 앱이 그 행을 영영 건너뛴다. 그래서 순번은 커밋된 행에만, 발행 함수 안에서 준다.

- 발행은 `pg_try_advisory_xact_lock`으로 DB 전체에서 한 번에 하나만 실행된다. 순번은 그 트랜잭션 안에서 받는다.
- 앞선 발행이 커밋해야 다음 발행이 시작되므로, 어느 순간 보이는 순번은 늘 앞에서부터 빈틈없는 범위다.
- 열려 있는 업무 트랜잭션이 잠근 행은 `SKIP LOCKED`로 건너뛰고, 그 트랜잭션이 커밋된 뒤 다음 발행에서 더 큰 순번을 받는다. 테스트로 확인했다.

**앱별 위치**: 로컬 사본은 앱 메모리에만 있으므로 위치도 앱 메모리에 둔다(DB 표 없음).

- 처음 값은 0이다. 시작 직후 첫 주기에 보관 중인 행을 한 번 더 읽어 지울 뿐이다(사본이 비어 있어 손해가 없다).
- 이미 끝났거나 30초 넘게 멈춘 앱을 기다려 행을 지울 필요는 없다. 모든 사본은 계산 후 최대 2초에 만료된다. 그래서 2초보다 오래된 무효화는 어떤 앱에도 필요 없다.
- 그래서 정리는 기존 보관 기한(`visible_since` + 30초)만으로 충분하다. "모든 살아 있는 앱이 읽었는지"는 추적하지 않았다.
- 정리 작업은 10초마다 4,096행만 지웠다. 발행된 행은 30초 남으므로 바쁜 시간엔 한 번에 다 못 지울 수 있어, 4,096행보다 적게 지워질 때까지 반복하게 했다.

**Redis 표식은 공유 위치 하나**: 앱마다 표식을 바꾸면 변경 하나에 앱 수만큼 세대가 바뀐다. 그 사이 계산해 둔 Redis 값을 버리게 된다.

- `availability_cache_cursor('redis')` 한 행에 모든 앱이 함께 쓰는 위치를 둔다. 먼저 읽은 앱이 표식을 바꾸고 `greatest`로 위치를 올린다. 다른 앱은 새 행을 찾지 못한다.
- 두 앱이 정확히 같은 순간에 읽으면 둘 다 바꿀 수 있다. 기존 삭제 방식도 여러 앱이면 같았다. 위치를 잠그고 Redis 호출을 기다리게 하는 것보다 낫다고 봤다.

**스위치를 끈 상태**: 발행 함수를 부르지 않는다. 그래서 `seq`는 늘 NULL이고 슬롯 재사용·합치기·삭제가 모두 전과 같다. drain은 기존 코드(읽기 → Redis 표식 → 삭제) 그대로다. 마이그레이션은 열·표·함수만 더하고 `dirty_availability`와 트리거는 바꾸지 않았다.

**사본 수명**: 값이 가진 만료 시각보다 길게 두지 않는다.

- DB로 계산한 값은 기존처럼 `cacheableDay`의 만료 시각까지다(계산 시작 + 2초, 자정, 예약 마감, 선점 만료 중 가장 이른 때).
- Redis 값은 조회 스크립트가 함께 돌려주는 `PTTL`을 조회 **시작** 시각에 더한다. Redis 값보다 늦게 끝나지 않는다. 그래서 응답 값은 지금처럼 계산 시작에서 최대 2초 전 값이다.

**경합 하나는 허용했다**: 계산이나 Redis 조회가 무효화 커밋 전 스냅샷을 읽은 뒤, 무효화가 사본을 지운 다음에 그 값을 넣을 수 있다. 그 값은 자기 만료 시각(계산 후 최대 2초)까지 남는다. 기존 Redis 경로와 같은 계약 안이다.

- 같은 앱에서는 drain이 Redis 표식을 먼저 바꾸고 로컬 사본을 나중에 지운다. 지운 직후의 조회가 옛 세대의 Redis 값을 다시 채우는 일을 줄이기 위해서다.
- 조회 결과로 예약 생성 성공을 보장하지 않는 원칙은 그대로다.

**지표**:

- `availability.cache.local.hit`(기존 이름, 로컬 응답)과 새 `availability.cache.local.miss`를 쓴다.
- 켠 상태에서는 모든 조회가 둘 중 하나를 센다. 로컬 응답 비율 = hit / (hit + miss)다.
- 끈 상태에서는 기존처럼 DB 직접 계산 경로에서만 센다. miss는 이번에 더했다.

## 실제 변경

- `V62__publish_availability_invalidations_in_commit_order.sql`: 다음을 더했다. 기존 열·함수는 바꾸지 않았다.
  - 시퀀스 `availability_cache_invalidation_seq`, 열 `seq`, 부분 인덱스
  - 표 `availability_cache_cursor`(`redis` 행 0)
  - 함수 `publish_availability_invalidations()`
- `AvailabilityCache`:
  - 스위치 `availability.cache.local-first.enabled`(기본 false)를 추가했다.
  - 켜면 조회 첫 단계에서 로컬 사본을 확인한다. Redis 적중값과 캐시 미스 계산값도 사본에 넣는다.
  - drain은 발행 → Redis 표식(공유 위치) → 로컬 사본 삭제(앱 위치) 순서다. 끄면 drain이 기존 경로를 그대로 쓴다.
  - 조회 스크립트가 `PTTL`도 돌려준다. 끈 상태에서는 쓰지 않는다.
  - 보관 정리는 4,096행보다 적게 지워질 때까지 반복한다.
- `deploy/docker-compose.yml`: `AVAILABILITY_CACHE_LOCAL_FIRST_ENABLED`(기본 false).
- 문서: [Redis 제품 경로](../docs/redis-product.md) 설정 표.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 두 앱의 로컬 무효화 지연 | `LocalFirstInvalidationTest.bothAppsDropTheirLocalCopyWellWithinTwoSecondsOfTheCommit`. 같은 PG·Redis를 쓰는 `AvailabilityCache` 인스턴스 둘(각자 로컬 사본), 각자 100ms 주기 drain. 매장 테이블 추가 커밋부터 두 사본이 모두 사라질 때까지 잰다 | 통과. 116~120ms(두 번 실행). 1초 안을 단언한다. 사본은 2초 뒤 스스로도 만료되므로 2초로 단언하면 무효화가 없어도 통과한다. 그래서 더 짧게 잡았다. 로컬 삭제를 일부러 끈 코드에서는 실패함을 확인했다. 무효화 뒤 두 앱 모두 새 값(테이블 2개)을 응답 |
| Redis 표식은 변경마다 한 번 | 같은 클래스. A가 drain하면 매장 세대가 바뀌고, 이어서 B·A가 drain해도 그대로. 공유 위치 = 최대 `seq` | 통과 |
| 끈 상태의 drain | 같은 클래스 `withoutLocalFirstTheDrainerMarksOnceAndDeletes`: 표식 한 번, 행 삭제, 두 번째 drain에서 표식 그대로, Redis 값은 로컬에 넣지 않음, 공유 위치 그대로 | 통과. 기존 `AvailabilityCacheRedisTest`(행이 지워질 때까지 기다림)도 통과 |
| 끈 상태의 조회 | `SharedAvailabilityCacheTest`: 기존 12개(장애 중 로컬 사본, Redis 결과 미보관 등)와 `withoutLocalFirstEveryReadStillGoesToRedis`(조회 스크립트가 TTL을 돌려줘도 Redis 적중값을 로컬에 두지 않음) | 통과 |
| 켠 상태의 조회 | `localFirstServesARedisHitLocallyNoLongerThanItsRedisTtl`(TTL 1,500ms 값은 1,499ms까지 로컬, 1,500ms에 다시 Redis, hit·miss 각 1), `localFirstKeepsValuesItComputedOnARedisMiss` | 통과 |
| 발행 규칙 | `AvailabilityInvalidationMailboxTest`: 발행된 행은 뒤의 쓰기에 바뀌지 않고 새 대기 행이 더 큰 `seq`를 받음, 열린 트랜잭션의 행은 커밋 뒤 이미 보인 순번보다 큰 순번으로 발행. 기존 3개(합치기, 반대 순서 쓰기, 동시 쓰기 4개 행 상한)도 그대로 | 통과 |
| 전체 빌드 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_c … REDIS_PORT=56393 ./gradlew build` | 성공. 154개 클래스, 테스트 1,430개, 실패·오류·건너뜀 0(`build/test-results/test/*.xml` 집계). 첫 실행에서는 결제 통합 테스트 2개(`PaymentIsolationIntegrationTest`, `PaymentStaleWorkerIntegrationTest`)가 고정 포트 19084 `BindException`으로 기동하지 못했다. 같은 맥북에서 다른 작업자의 빌드가 같은 고정 포트를 쓴 것으로 보인다. 다시 실행해 위 결과를 얻었다 |

CI·배포·부하 측정은 하지 않았다(통합 뒤 D가 측정).

## 남은 점과 후속 작업

- **모든 앱에 같은 값을 줘야 한다.** 끈 앱의 drain은 행을 지운다. 그래서 켠 앱이 섞이면 그 앱들이 무효화를 놓친다(최대 2초 만료로 계약은 지켜진다). 롤링 배포 중에는 섞일 수 있다.
- **행 수**: 켜면 발행된 행이 30초 남는다. 100ms마다 매장·동시 쓰기당 최대 한 행이 발행되므로, 쓰기가 계속되는 매장은 30초에 최대 약 300행이 쌓인다. 측정에서 표 크기와 정리 시간을 같이 본다.
- **Redis 표식 처리량**: 기존과 같이 주기마다 128행이다.
- R3(Redis 장애 중 만료 값 우선 응답)·R5(복구 완충)는 이 로컬 사본을 그대로 쓴다.
