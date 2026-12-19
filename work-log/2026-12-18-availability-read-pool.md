# 예약 가능 시간 계산 전용 조회 풀 (고도화 R1)

- 작업일: 2026-12-18
- 관련 이슈·PR·Notion: 고도화 계획 R1(결정 15·16). 이전 판단은 [Redis 장애 중 대체 캐시와 DB 보호](329-availability-fallback-guard.md)의 "기능별 연결 풀 분리(범위 밖)" 후속
- 기준 브랜치·커밋·환경: 작업 브랜치 `고도화-캐시`, 기준 `origin/dev@14efb12`. 검증은 MacBook의 고도화 테스트 전용 PostgreSQL(`catchtable_test_c`)·Redis(56393)

## 배경과 목표

데이터소스는 Boot 자동 구성 하나(배포 Hikari 12개)다. 329에서 Redis 장애 중 DB 직접 계산을 풀의 1/3(4개) 허가로 묶었지만 같은 풀이라, 캐시 미스 계산(허가 없음)이나 다른 경로의 폭주가 예약 선점·웨이팅·결제 쓰기와 연결을 다툰다. R1은 예약 가능 시간 계산만 별도 풀로 보내 쓰기와 연결을 나눈다.

완료 조건: 스위치 기본값은 기존 단일 풀, 켜면 총 12개를 쓰기 8 + 조회 4로 나눔, 조회 풀이 바닥나도 예약 선점이 성공, Flyway·`ddl-auto: validate`·`statement_timeout`·읽기 전용 `REPEATABLE READ` 유지, 두 풀의 Hikari 지표가 풀 이름으로 구분.

## 판단과 근거

**연결을 고르는 방식: 라우팅 DataSource 하나**

계산 경로(`ReservationAvailabilityService`)는 JPA 리포지토리와 `@Transactional(readOnly, REPEATABLE_READ)`를 쓴다. 두 번째 EntityManagerFactory·트랜잭션 매니저를 두면 같은 리포지토리를 두 벌로 나눠야 하고, 계산을 JDBC로 다시 쓰면 이미 검증된 계산과 스냅샷 동작을 바꾼다. 그래서 JPA·JdbcTemplate·트랜잭션 매니저가 쓰는 주 DataSource를 `AbstractRoutingDataSource`로 바꾸고, 스레드 표시가 있을 때만 조회 풀에서 연결을 빌린다. `AvailabilityCache`가 트랜잭션 밖에서 계산 호출을 `AvailabilityReadPool.read(...)`로 감싼다. 트랜잭션은 시작할 때 연결을 빌려 끝까지 쓰므로 한 트랜잭션이 두 풀에 걸치지 않는다.

**스위치를 끈 상태**: 설정 클래스 전체가 `@ConditionalOnProperty`라 빈을 하나도 만들지 않는다. Boot 자동 구성의 단일 Hikari(풀 이름 `HikariPool-1`)와 Flyway 전용 연결이 그대로다. `read(...)`는 표시만 하고 아무도 읽지 않는다.

**크기**: 총수는 지금처럼 `spring.datasource.hikari.maximum-pool-size`(배포 12)이고, 켜면 그 안에서 나눈다. 같은 Compose 값에서 스위치만 바꿔 전후를 재기 위해서다. `availability.read-pool.size` 기본 0은 총수의 1/3(최소 1)로 배포는 쓰기 8 + 조회 4, 대당 4개인 3대 측정 구성은 쓰기 3 + 조회 1이다. 쓰기 풀이 0이 되는 값은 기동 때 실패시킨다. 두 풀 모두 `spring.datasource.hikari.*`를 그대로 받아 `connection-init-sql`(statement_timeout 30초)·연결 대기 등이 같다.

**Flyway**: `spring.flyway.user`가 있으면 Boot는 주 DataSource에서 연결 정보를 꺼내 전용 연결을 만드는데, 라우팅 DataSource에서는 꺼낼 수 없다. 켠 경우에만 같은 URL·계정의 `SimpleDriverDataSource`를 `@FlywayDataSource`로 주어 기존과 같은 전용 연결(풀 아님, statement_timeout 없음)을 유지했다.

**세마포어 허가**: 조회 풀을 켜면 기본 허가(`db-permits: 0`)를 조회 풀 전체(배포 4)로 했다. 1/3 규칙은 같은 풀에서 2/3를 쓰기에 남기려던 것인데, 이제 풀 경계가 쓰기를 지키므로 조회 풀 안에서 다시 남길 이유가 없다. 조회 풀의 1/3(1개)로 두면 장애 중 계산 능력만 4분의 1로 준다. 허가 수 = 조회 풀 크기라 Redis 장애 중(모든 계산이 허가 경로) 허가를 잡은 요청은 Hikari를 기다리지 않는다. Hikari는 연결 대기를 250ms 밑으로 못 줄이므로 100ms 대기와 503은 세마포어가 그대로 맡는다(결정 16). 배포 수치는 이전과 같은 4라, 전후 비교에서 차이는 풀 분리만이다. `db-permits`를 양수로 주면 지금처럼 그 값을 쓴다.

**풀 이름(지표 `pool` 태그)**: 쓰기 `catchtable-write`, 조회 `catchtable-read`. 쓰기 풀은 조회 이외의 읽기(JPA 조회, 스케줄러)도 맡지만 계획의 용어("쓰기 풀")를 따랐다.

## 실제 변경

- `global/config/AvailabilityReadPool`(새): 스위치, 두 Hikari 풀, `@Primary` 라우팅 DataSource, Flyway 전용 연결, `read(...)`.
- `AvailabilityCache`: `cacheableDay`(Redis 미스·장애 경로)와 캐시를 끈 경우의 `getAvailability`를 `read(...)`로 감쌈. `derivedPermits`가 라우팅 DataSource면 조회 풀 크기를 씀. 인원 0 이하는 DB 전에 400이라 감싸지 않았다. 단건 테이블 수량 조회(`/tables`)는 예약 생성 검증과 같은 계열이라 주 풀에 두었다.
- `deploy/docker-compose.yml`: `AVAILABILITY_READ_POOL_ENABLED`(기본 false), `AVAILABILITY_READ_POOL_SIZE`(기본 0).
- 문서: [Redis 제품 경로](../docs/redis-product.md) 설정 표.
- 마이그레이션 없음.

## 검증

| 확인한 내용 | 실제 명령 또는 방법·환경 | 결과·근거 |
| --- | --- | --- |
| 끈 상태가 기존과 같음 | `AvailabilityReadPoolOffTest`: DataSource 빈 1개(Boot의 `HikariDataSource`), 설정 클래스 없음, `read(...)` 안의 조회도 같은 풀 | 통과. 기존 `StatementTimeoutTest`·`SharedAvailabilityCacheTest`(1/3 허가)·`AvailabilitySnapshotTest`도 끈 상태로 전체 빌드에서 통과 |
| 크기 계산 | `AvailabilityReadPoolTest.sizesFollowTheTotal`: 12→4, 4→1, 지정 3, 쓰기 0이 되는 값·음수는 실패 | 통과 |
| 켠 상태의 풀·세션 설정 | 같은 클래스(총 6 → 쓰기 4 + 조회 2): 풀 이름·크기, 두 풀의 `statement_timeout` 30s, Flyway 연결은 풀이 아니고 0 | 통과. 켠 컨텍스트가 기동하므로 Flyway 검증·JPA `ddl-auto: validate`도 통과 |
| 조회 범위만 조회 풀 | `read(...)` 안의 읽기 전용 `REPEATABLE READ` 트랜잭션이 조회 풀 연결 1개를 쓰고 `transaction_read_only=on`·`repeatable read`·30s, 밖의 트랜잭션은 조회 풀을 쓰지 않음 | 통과 |
| 조회 풀이 바닥나도 쓰기 성공 | 조회 풀 2개를 테스트가 모두 빌린 상태에서 `AvailabilityCache.get`이 조회 풀 대기열에 들어감(`threadsAwaitingConnection=1`), 그동안 `ReservationService.createHold` 성공, 반납 뒤 조회가 끝나고 선점된 10시 슬롯 수량 0 | 통과 |
| 테스트가 라우팅을 실제로 확인하는지 | 라우팅이 항상 쓰기 풀을 고르게 임시로 바꿔 실행 | 위 두 테스트가 실패(조회 풀 사용 0)함을 확인하고 되돌림 |
| 허가 수 | `SharedAvailabilityCacheTest.readPoolPermitsAreTheWholeReadPool`: 쓰기 8·조회 4 → 4 | 통과 |
| 지표 | `hikaricp.connections.max{pool=catchtable-read}`=2, `{pool=catchtable-write}`=4, `hikaricp.connections.active{pool=catchtable-read}`≥1 | 통과 |
| 전체 빌드 | `DB_HOST=localhost DB_PORT=55432 DB_NAME=catchtable_test_c … REDIS_PORT=56393 ./gradlew build` | 성공. 153개 클래스, 테스트 1,422개, 실패·오류·건너뜀 0 (`build/test-results/test/*.xml` 집계) |

CI·배포·측정은 하지 않았다(총괄이 통합 뒤 D가 측정).

## 남은 점과 후속 작업

- **조회 풀의 캐시 미스 계산은 허가가 없다.** Redis 정상 중 서로 다른 키의 미스가 몰리면 조회 풀 4개가 차고 나머지 조회는 Hikari 연결 대기(기본 30초)까지 기다린다. 이제 쓰기는 막히지 않지만 조회 지연은 남는다. 복구 직후 미스 폭주는 R5(복구 완충)에서 다룬다. 장애와 회복이 섞인 순간에는 허가를 잡은 요청도 미스 계산이 쥔 연결을 기다릴 수 있다.
- **조회 풀은 첫 조회 때 시작한다**(Hikari 지연 시작). 그 전에는 `pool=catchtable-read` 지표가 없다. 측정은 준비 구간 뒤부터 본다.
- 기존 Grafana `jvm.json`의 Hikari 패널은 풀을 합산한다. 풀별 패널은 측정(D) 범위다.
