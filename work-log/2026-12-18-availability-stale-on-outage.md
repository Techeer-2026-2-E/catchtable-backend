# Redis 장애 중 만료된 예약 가능 시간 사본 우선 응답 (고도화 R3)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 R3(결정 18). 바탕은 [로컬 사본 먼저 읽기(R2)](2026-12-18-availability-local-first.md), [조회 풀(R1)](2026-12-18-availability-read-pool.md), [장애 중 대체 캐시(329)](329-availability-fallback-guard.md)
- 기준 브랜치·커밋·환경: 작업 브랜치 `고도화-캐시`(R2 `97228f7`에 `feat/hardening` 병합), 기준 `origin/dev@14efb12`. 검증은 MacBook의 고도화 테스트 전용 PostgreSQL(`catchtable_test_c`, 병합 뒤 Flyway 순서 때문에 다시 만듦)·Redis(56393)

## 배경과 목표

Redis 장애 중에는 로컬 사본이 만료되면(최대 2초) 다음 조회가 DB 계산 허가(배포 4개, 대기 100ms)를 기다린다. 서로 다른 키가 몰리면 허가가 모자라 503 `AVAILABILITY_BUSY`가 난다. R3는 장애 중에만 만료된 사본을 최대 5초 더 바로 응답하고, 다시 계산하는 일은 요청 밖으로 옮긴다.

완료 조건:

- 스위치를 끄면 기존 동작과 같다.
- Redis가 정상일 때는 만료 값을 응답하지 않는다.
- 무효화된 값은 만료 값으로도 되살아나지 않는다.
- 같은 키의 뒤 갱신은 하나만 돈다.
- 갱신은 기존 허가와 조회 풀을 거친다.

## 판단과 근거

**적용 조건은 Redis 조회 실패뿐이다**: 만료 값은 Redis 조회가 `RedisException`으로 실패한 경로에서만 쓴다. 다음 경로는 그대로다.

- 무효화 추적이 꺼진 경로(앱 시작 직후 등): Redis 장애가 아니므로 쓰지 않는다.
- Redis가 정상일 때: 만료된 사본을 버리고 Redis·DB에서 읽는다. 계약 최대 2초 그대로다.

**무효화된 값이 되살아나지 않게 하는 방법**: 만료 값도 Caffeine 사본에서만 꺼낸다. 그래서 무효화가 사본을 지우면 꺼낼 값이 없다. 확인한 점은 셋이다.

1. **장애 중에도 무효화가 돈다.** R2의 `drain()`은 PG 발행(`publish_availability_invalidations`) → Redis 표식 → 로컬 삭제 순서다. Redis 단계의 `RedisException`은 잡고 넘어가므로 발행과 로컬 삭제는 장애 중에도 실행된다.
   - 일찍 반환하는 `tracking` 확인은 Redis가 아니라 PG의 추적 스위치다. 앱 안에서 한 번 켜지면 꺼지지 않는다.
   - 켜지기 전 경로에서는 만료 값을 쓰지 않는다.
   - Redis를 연결 거부 주소로 둔 실제 PG 테스트로 확인했다.
2. **무효화 목록이 최신일 때만 만료 값을 쓴다.** PG도 함께 끊기거나 drain이 밀리면 무효화를 읽지 못한다. 그 상태에서 만료 값을 주면 지워졌어야 할 값을 줄 수 있다.
   - 그래서 로컬 삭제를 마지막으로 끝낸 시각(조회 시작 기준)이 1초 안일 때만 만료 값을 쓴다. 평소 주기는 100ms다.
   - 1초를 넘으면 기존처럼 DB 계산(허가·대기·503)으로 간다.
   - 남는 지연은 R2와 같은 무효화 반영 지연(약 0.1초, 다른 앱의 발행 주기 포함)이다.
3. **local-first가 켜져 있어야 한다.** 로컬 삭제는 R2의 발행 목록을 읽는 local-first 경로에만 있다.
   - local-first 없이 이 스위치만 켜면 무효화를 반영하지 못하는 만료 값을 줄 수 있다. 그래서 기동 때 실패시킨다.
   - 조용히 무시하면 측정할 때 켰다고 생각한 동작이 실제로 꺼져 있게 된다.

**만료 값의 수명**: Caffeine에서 사본을 지우는 시각을 값의 만료 시각 + 5초로 늦췄다(꺼짐이면 + 0이라 그대로다).

- 평소 조회(`fresh`)는 지금처럼 값의 만료 시각으로 판단한다.
- 만료 값 판단(`servableStale`)만 + 5초까지 본다.
- 경계: 만료 + 5초 − 1ms까지는 응답하고, + 5초부터는 응답하지 않는다. 시간은 기존 `Clock`이다.

**뒤 갱신**:

- 같은 키는 `refreshing` 집합으로 하나만 돈다.
- 가상 스레드에서 기존 `compute(query, null)`을 그대로 부른다. 같은 키의 계산 합치기, 공정 세마포어 `tryAcquire(100ms)`, R1 조회 풀, 사본 저장이 모두 같다.
- 성공하면 새 값이 만료 값을 덮는다.
- 실패(허가 없음, DB 오류)하면 만료 값을 그대로 두고 다음 만료 값 응답 때 다시 시도한다.
- 뒤 갱신이 허가를 못 받아도 사용자는 이미 응답을 받았으므로 `availability.cache.busy`(503 지표)는 세지 않는다. `stale.refresh.failure`로 센다.
- 가상 스레드를 쓴 이유: 허가 대기(최대 100ms)를 요청 스레드나 Tomcat 풀에서 하지 않고, 실행기 크기를 따로 정하지 않아도 동시 갱신 수가 허가 수로 묶인다.

**뒤 갱신과 앞 계산이 같은 허가를 다툰다**: 공정 세마포어라 먼저 줄 선 뒤 갱신이 앞 계산(만료 값이 없는 키)보다 먼저 허가를 받을 수 있다. 계획이 "같은 허가·100ms 대기"를 정했으므로 그대로 두었다.

- 만료 값 덕분에 앞 계산 자체가 줄어 전체 503은 줄 것으로 예상한다. 측정에서 503 비율과 `stale.refresh.failure`를 같이 봐야 한다.
- 늘어난다면 뒤 갱신만 대기 없이 `tryAcquire()`로 바꾸는 것이 다음 선택지다.

**지표**:

- `availability.cache.stale.served`: 만료 값 응답 수
- `availability.cache.stale.refresh`: 뒤 갱신 성공 수
- `availability.cache.stale.refresh.failure`: 뒤 갱신 실패 수
- 만료 값 응답 앞에는 R2의 `local.miss`가 한 번 세진다. 장애 중 로컬 응답 비율은 (`local.hit` + `stale.served`) / (`local.hit` + `local.miss`)다.

## 실제 변경

- `AvailabilityCache`:
  - 스위치 `availability.cache.stale-on-outage.enabled`(기본 false)와 `max-stale`(기본 5s)을 추가했다. local-first 없이 켜면 기동 실패다.
  - Caffeine 보관 시간에 만료 값 구간을 더했다.
  - Redis 조회 실패 경로에서 만료 값 응답과 뒤 갱신을 한다.
  - 로컬 삭제를 마친 시각을 기록한다.
  - 뒤 갱신은 503 지표를 세지 않는다.
- `deploy/docker-compose.yml`: `AVAILABILITY_CACHE_STALE_ON_OUTAGE_ENABLED`(기본 false), `AVAILABILITY_CACHE_STALE_ON_OUTAGE_MAX_STALE`(기본 5s). 다른 작업자의 줄은 그대로 두었다.
- 계약 문서: "최대 2초"를 적은 곳을 grep으로 찾아 "Redis 장애 중에는 최대 2초 + 5초(켠 경우)"로 고쳤다.
  - [Redis 제품 경로](../docs/redis-product.md)의 설정 표·로컬 사본 설명·신선도 경계
  - [배포 안내](../deploy/README.md)
  - [확인할 사항](../docs/OPEN_ITEMS.md)
  - 지난 작업 기록은 당시 근거라 고치지 않았다. 정본인 Notion 명세는 이 작업 범위 밖이라 고치지 않았다(건하가 결정).
- 마이그레이션 없음.
- 조회 결과로 예약 생성 성공을 보장하지 않는 원칙은 그대로다. 생성은 기존 행 잠금·시간 중복 제약이 결정한다.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 만료 직후 응답과 하나의 뒤 갱신 | `SharedAvailabilityCacheTest.justExpiredCopyIsServedWhileOneBackgroundRefreshReplacesIt`: 뒤 갱신을 붙잡아 둔 동안 두 번 모두 만료 값을 바로 받음, 계산은 1회만 추가, 풀면 새 값, `busy` 0 | 통과 |
| 5초 경계·5초 넘음·뒤 갱신 실패 | `staleWindowEndsAtFiveSecondsAndAFailedRefreshKeepsTheCopyUntilThen`: 만료 + 5초 − 1ms 응답, 갱신 실패 뒤에도 같은 값, 만료 + 5초에는 앞 계산(실패 그대로 전달) | 통과 |
| 무효화 목록이 오래되면 쓰지 않음 | `noStaleCopyWhenTheInvalidationFeedIsNotCurrent`(마지막 로컬 삭제 2.5초 전) | 통과 |
| Redis 정상이면 쓰지 않음 | `redisUpNeverServesAnExpiredCopy` | 통과 |
| 끈 상태 | `withoutStaleOnOutageAnExpiredCopyIsRecomputed`, 기존 `redisOutageServesTheLocalCopyUntilItsExpiry`(2초에 다시 계산) 등 기존 테스트 전부 | 통과 |
| local-first 필수 | `staleOnOutageNeedsTheLocalFirstFeed` | 통과 |
| 무효화된 값은 만료 값으로 되살아나지 않음 | `LocalFirstInvalidationTest.anInvalidatedCopyIsNotServedStaleDuringARedisOutage`: Redis는 연결 거부 주소, PG는 실제 DB. 변경 없는 만료 값은 응답·뒤 갱신, 테이블 추가 커밋 → 장애 중 drain → 테이블 2개를 새로 계산, 만료 값 응답 수 그대로 | 통과. 로컬 삭제가 아무것도 지우지 않게 바꾼 코드에서는 만료 값(테이블 1개)을 응답해 실패함을 확인하고 되돌렸다 |
| 전체 빌드 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_c … REDIS_PORT=56393 ./gradlew build` | 성공(첫 실행). 160개 클래스, 테스트 1,460개, 실패·오류·건너뜀 0(`build/test-results/test/*.xml` 집계) |

CI·배포·부하 측정은 하지 않았다(통합 뒤 D가 측정).

## 남은 점과 후속 작업

- 뒤 갱신이 앞 계산과 같은 공정 세마포어를 쓴다. 503이 오히려 늘면 뒤 갱신만 대기 없이 허가를 잡게 바꾼다(위 근거).
- Notion API 계약의 "최대 2초"는 고치지 않았다. 켜기 전에 정본을 맞춰야 한다.
- R5(복구 완충)는 Redis 복구 직후 캐시 미스 계산의 동시성을 다룬다.

## 2026-12-18 정정: "무효화된 값은 되살아나지 않는다"의 범위 (검토 L1)

위 판단의 2번까지는 "이미 사본에 있던 값"에만 맞았다. 무효화 커밋 전에 읽은 계산이 로컬 삭제 **뒤에** 사본에 들어가면, 그 사본은 지워지지 않았다. 그래서 장애 중 만료 뒤 5초 더 응답될 수 있었다(계약 수치 2초 + 5초 안). `remember`가 매장별 무효화 기록을 확인하게 고쳐 이 경우도 막았다. 남는 것은 무효화 목록 자체의 반영 지연(약 0.1초)뿐이다. 자세한 방식과 테스트는 [R2 기록의 정정](2026-12-18-availability-local-first.md#2026-12-18-정정-무효화-뒤에-들어온-사본-검토-l1)에 있다.
