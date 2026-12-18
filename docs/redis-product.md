# 예약 가능 시간 캐시와 웨이팅 접수 장부

날짜별 예약 가능 시간은 앱들이 같은 Redis에서 읽는다. 웨이팅은 PostgreSQL이 발급한 접수 순서대로 처리하고, 별도의 Redis가 처리할 매장·접수일을 워커에 알린다. 신규 스키마만 적용한 상태에서는 예약 조회와 웨이팅이 기존 경로를 사용한다. 고객 요청과 반환 필드는 [웨이팅 API 인계](frontend/waiting-receipt-lifecycle.md)에 있다.

## 켜는 단위와 장애 중 동작

| 설정 | 동작 |
| --- | --- |
| `availability.cache.enabled`, `availability.cache.uri` | 앱 기본값은 꺼짐. 배포 Compose(`deploy/`)는 2026-12-04부터 기본으로 켠다. 날짜별 `GET /api/user/stores/{storeId}/availability`만 적용한다. 모든 앱의 캐시 URI와 prefix를 맞춘다. |
| `availability.cache.db-permits`, `availability.cache.db-wait` | Redis 장애나 무효화 추적이 꺼진 동안 동시에 DB 계산을 시작할 수 있는 앱별 대표 요청 수. 기본값은 Hikari 최대 연결 수의 1/3(최소 1, 배포 12개면 4)이고 나머지는 같은 장애 중에도 필요한 예약·웨이팅·결제 쓰기에 남긴다. 자리가 없으면 먼저 온 요청부터 `db-wait`(기본 100ms, 요청 스레드 절반 이하가 기다리도록 정함)까지 기다리고, 그래도 없으면 503과 재시도 간격을 반환한다. 조회 풀을 켜면 기본값은 조회 풀 전체다. |
| `availability.cache.local-first.enabled` | 기본 꺼짐(앱 안의 사본은 Redis 없이 DB로 계산할 때만 읽고 쓴다). 켜면 Redis가 정상이어도 앱 안의 사본(1단)을 먼저 읽고 없을 때 Redis(2단)를 읽는다. 사본의 수명은 그 값의 만료 시각까지다(Redis 값이면 남은 TTL, 최대 2초). 무효화 행은 커밋 순서 번호(`seq`)를 받아 30초 보관되고, 각 앱이 100ms마다 자기 위치 뒤의 행을 읽어 자기 사본을 지운다. Redis 표식은 공유 위치(`availability_cache_cursor`)로 변경마다 한 번 바꾼다. 모든 앱에 같은 값을 준다. 지표 `availability.cache.local.hit`·`local.miss`. [기록](../work-log/2026-12-18-availability-local-first.md) |
| `availability.cache.stale-on-outage.enabled`, `availability.cache.stale-on-outage.max-stale` | 기본 꺼짐. 켜면 Redis 장애 중에만 만료된 로컬 사본을 만료 후 `max-stale`(기본 5초)까지 바로 응답하고, 같은 키마다 하나의 뒤 갱신이 같은 DB 허가·대기·조회 풀로 다시 계산한다. 그래서 장애 중 응답은 계산 시작부터 최대 2초 + 5초 전 값일 수 있다. Redis가 정상이면 만료 값을 응답하지 않는다. 무효화 목록을 최근 1초 안에 읽은 앱만 만료 값을 응답한다. `local-first`가 켜져 있어야 한다(아니면 기동 실패). 지표 `availability.cache.stale.served`, `stale.refresh`, `stale.refresh.failure`. [기록](../work-log/2026-12-18-availability-stale-on-outage.md) |
| `availability.cache.recovery-guard.enabled`, `availability.cache.recovery-guard.duration` | 기본 꺼짐. 앱이 Redis 연결을 새로 잡아 조회 캐시 이름공간을 바꾼 시각(시작 직후 첫 연결 포함)부터 `duration`(기본 5초) 동안, Redis 정상 경로의 캐시 미스 계산도 장애 경로와 같은 DB 허가(`db-permits`)와 대기(`db-wait`)를 거친다. 자리가 없으면 503 `AVAILABILITY_BUSY`다. 같은 키의 동시 미스는 지금처럼 하나로 합친다. 구간은 앱마다 자기 기준이다. 지표 `availability.cache.recovery.active`(게이지), `availability.cache.recovery.limited{outcome=permitted\|rejected}`. [기록](../work-log/2026-12-18-availability-recovery-guard.md) |
| `availability.read-pool.enabled`, `availability.read-pool.size` | 기본 꺼짐(Boot 자동 구성 단일 풀). 켜면 Hikari 최대 연결 수를 쓰기 풀 `catchtable-write`와 예약 가능 시간 계산 전용 조회 풀 `catchtable-read`로 나눈다. `size` 기본 0은 총수의 1/3(최소 1, 배포 12개면 쓰기 8 + 조회 4)이고 쓰기 풀이 1개 이상 남아야 한다. 날짜별 조회의 DB 계산(캐시 미스·Redis 장애·캐시 꺼짐)만 조회 풀을 쓴다. Flyway는 기존처럼 전용 연결을 쓴다. [기록](../work-log/2026-12-18-availability-read-pool.md) |
| `waiting.dispatch.enabled`, `waiting.dispatch.uri`, `waiting.dispatch.sentinel-password` | 워커 기본 꺼짐. 전환 전 모든 앱에 같은 대기열 연결 정보와 워커 설정을 적용한다. 앱 기본값과 제공 구성의 Sentinel 그룹 이름은 `ct-waiting`이다. 데이터 노드와 Sentinel 인증값은 런타임 비밀로 전달한다. `/actuator/health`는 켠 Redis에 연결할 수 없거나, 워커가 꺼진 앱에서 처리되지 않은 장부 작업이 보이면 `DEGRADED`(HTTP 200)를 반환한다. |
| `waiting_intake_policy`, `waiting_intake_day` | 매장에서 새 방식을 한 번 켜면 그날부터 이어진다. 서울 날짜가 바뀐 뒤 첫 신청이 그날의 경로와 미완료 한도를 고정한다. Redis 대기열이 중단돼도 PG 여유 안에서 신규 수락하고, 가득 차면 429를 준다. 이 동안 워커는 PG 장부에서 미완료 매장을 직접 읽어 번호를 계속 발급하고, 한산한 매장의 첫 신청도 같은 요청 안에서 번호를 받는다. 기존 표의 조회·재시도·취소는 계속 처리한다. |
| `waiting_registration_permit` | 번호 발급 트랜잭션이 커밋할 때까지 허가 행을 잠근다. V48의 초기값은 DB 전체 2개다. 장부를 사용하는 기간에는 기존 경로의 번호 발급도 같은 허가를 사용한다. |
| `waiting.intake.batch.enabled`, `waiting.intake.async.enabled` | 기본 꺼짐. 매장별 한 묶음은 최대 256건이다. 평상시는 최대 2ms, 4건 이상이 모인 경우 최대 48ms 안에 커밋 작업을 시작한다. 고부하 HTTP 모드에서는 가상 작업자가 PG 커밋을 기다린다. 서블릿 처리를 시작한 요청 수는 JVM 최대 힙 512KiB당 1개, 최대 2,048개로 제한한다. `waiting.intake.async.max-in-flight`로 더 줄일 수 있다. 묶음 쓰기 작업자는 앱당 2개라, 묶음 안의 잠금 하나를 기다리는 시간은 `waiting.intake.batch.lock-timeout`(기본 5초, 1ms 이상)까지다. 잠금마다 따로 적용되므로 묶음 전체의 응답 시간 상한은 아니다. 한 SQL로 처리하는 경로는 넘으면 아무것도 쓰지 않고 일반 경로로 넘어간다. 일반 경로에서 넘으면 그 묶음은 롤백되고 503과 재시도 간격을 반환한다. 고객은 같은 요청 키로 다시 신청한다. |
| `waiting.dispatch.immediate`, `waiting.dispatch.poll-hint-seconds`, `waiting.dispatch.max-poll-seconds` | 한산한 매장의 첫 신청은 즉시 발급을 시도한다. 미완료 표의 기본 조회 간격은 2~10초다. `waiting.dispatch.admission-priority-ms`는 폭주 매장의 수락 커밋을 먼저 진행하는 최대 시간이다. 기본 1,800ms이며 가장 오래된 표가 이 시간을 넘으면 새 신청이 이어져도 워커가 진행한다. |

두 Redis 연결(조회 캐시, 웨이팅 대기열)은 실패가 이어지면 재연결 간격을 250ms부터 2배씩 2초까지 늘린다. 연결 뒤 명령이 처음 성공해야 간격을 초기화하므로, 연결은 되지만 응답하지 못하는 Redis에서도 간격이 늘어난다. 대기 중이거나 실패가 이어지는 중에 다른 요청이 연결을 시도하고 있으면 기다리지 않고 바로 대체 경로(로컬 사본·DB 계산, 웨이팅은 PG 직접 처리)로 간다. 그래서 Redis가 돌아온 뒤 최대 2초 늦게 다시 사용한다. 재연결은 무작위 지연 없이 같은 순간에 일어난다. 새 연결마다 조회 캐시 이름공간을 바꾸므로, 흩어서 붙으면 복구 직후 캐시를 여러 번 비우게 되기 때문이다.

장부 한도, 허가 수, 응답·회복 지연은 실험 후보값을 사용했다. 운영 확대는 별도 결정이다. 배치와 비동기 HTTP는 각각 끌 수 있다. 로컬 측정 때 앱 3대 합계 CPU 3개, heap 768MiB, Hikari 12개를 사용했다.

### 접수와 복구

1. 같은 매장·날짜의 장부 행에서 수용량과 다음 순번을 갱신한다. 표 ID, 회원·요청 키 및 최초 순번이 같은 PG 트랜잭션에서 커밋된 뒤 응답한다. 커밋 전 실패는 자리를 차지하지 않는다. 커밋 뒤 응답이 끊기면 같은 키로 원래 표를 조회한다.
2. Redis sorted set의 항목은 매장·접수일이다. Redis에 게시만 남거나 게시가 유실된 경우에도 DB에서 실제 미완료 선두·회원·순번을 확인한다. 장부에 없는 고객을 Redis에서 발급할 경로는 없다.
3. 워커는 매장별 PG 잠금, 만료 가능한 처리 권한, 트랜잭션 전체에 걸친 공통 등록 허가를 사용한다. 선두부터 최대 `waiting.dispatch.quantum`건(기본 16건)을 차례대로 번호 발급하며 중간 취소를 대조한다. 나중 표 때문에 묶음이 롤백되면 선두만 별도로 재시도한다. 실제 웨이팅·기존 이벤트·장부와 식당 번호 연결은 같은 트랜잭션에 기록한다.
4. 새 대기열 연결에서 미완료 매장·일자를 PG에서 다시 읽은 뒤 일을 가져온다. 연결할 수 없는 동안에는 같은 목록을 PG에서 바로 처리한다. 이후에도 주기적으로 누락을 채운다. AOF에 마지막 게시가 없거나 저장된 힌트가 오래됐어도 최초 순서는 장부에 남아 있다.
5. 매장 전환 함수 `enable_waiting_intake(store_id, effective_date, capacity)`는 이미 등록을 시작한 기존 경로를 보호한다. 이후 날짜는 같은 정책과 한도를 상속하고, 여러 앱이 동시에 첫 신청을 받아도 매장 잠금 안에서 당일 장부를 한 번 만든다. 다음 날짜부터 다른 한도를 예약할 수 있다. V43.1~V48에서 직접 만든 일자 행은 해당 날짜의 선택으로 보존한다. 기존 시범 매장을 이후 날짜에도 계속 운영하려면 위 함수로 시작일을 지정한다.
6. 상시 설정을 원복하는 `retire_waiting_intake(store_id, received_date)`는 그날까지의 미처리 표·취소·실제 번호와 순서를 대조한다. 미완료 상태가 있으면 false를 반환하고, 성공하면 해당 일자부터 기존 경로로 받는다. 이미 발급한 표의 URL과 키는 유지한다. 일회성 날짜 설정만 있던 기존 매장의 원복은 원래 날짜 범위를 사용한다. 로컬 `rollout.py expand`는 검증 판정이 부족하면 코드 2로 종료하며 매장을 추가하지 않는다.

### 예약 가능 시간

Redis 값 하나가 매장·서울 조회일·인원 수에 해당하는 하루 슬롯 JSON이다. PG를 읽기 전에 확보한 버전을 끝까지 사용한다. 버전 표식이 만료·축출되면 새 UUID를 사용한다. 계산이 늦게 끝나도 새 버전의 값을 덮어쓰지 않는다. 같은 버전·키의 동시 미스는 앱마다 하나만 계산한다. 앱 내부에는 진행 중인 계산과, Redis를 쓸 수 없거나 추적이 꺼져 DB로 바로 계산한 결과의 로컬 사본만 둔다. 로컬 사본은 Redis가 정상일 때는 넣지도 읽지도 않는다(`availability.cache.local-first.enabled`를 켜면 평소에도 먼저 읽는다). 수명은 그 값의 만료 시각(아래 2초·자정·마감·선점 만료 중 가장 이른 때)까지이고, 크기는 응답 슬롯 26만 개(실측 약 26MB)까지다. 넘치면 자주 조회되는 키를 남긴다.

예약·선점·취소·이동에 해당하는 이전/새 이용 구간과 전날 시작 슬롯을 포함해 무효화한다. 테이블·영업시간·예약 정책 변경은 매장 전체 인원에 적용한다. PG 업무 트랜잭션이 무효화 기록도 함께 저장한다. 커밋을 관측한 무효화 작업이 Redis 버전을 교체하며, 기본 확인 주기는 100ms다. 이 사이와 Redis 장애 중 신선도 경계는 계산 시작부터 최대 2초다. `availability.cache.stale-on-outage.enabled`를 켜면 **Redis 장애 중에만** 최대 2초 + 5초(`max-stale`)다. 로컬 사본 먼저 읽기를 끄면 장애 중 무효화가 로컬 사본에 반영되지 않아 이 경계로만 갱신된다. 켜면 장애 중에도 PG에서 무효화를 읽어 로컬 사본을 지우고(약 0.1초), 지워진 값은 만료 값으로도 응답하지 않는다. 서울 자정, 슬롯 예약 마감, 보호되지 않은 선점 만료가 더 빠르면 일찍 만료된다. 읽기로 TTL을 연장하지 않는다. 선점의 성공 여부는 기존 PostgreSQL 잠금과 시간 중복 배제 제약으로 결정한다.

같은 매장의 변경은 동시 쓰기 트랜잭션별 슬롯에 합쳐 둔다. 슬롯 하나가 날짜 32개를 초과하면 매장 전체를 무효화한다. Redis 중단 중 같은 매장에 변경이 계속되어도 커밋 수만큼 새 행을 쌓지 않는다.

한 번 켠 무효화 추적은 앱 설정을 꺼도 DB에 남아 예약·테이블·영업시간 쓰기마다 기록을 만든다. 모든 앱에서 `availability.cache.enabled`를 끈 뒤 `UPDATE availability_cache_control SET tracking = false WHERE id = 1`로 멈춘다. 캐시를 켠 앱이 남아 있으면 그 앱은 무효화 없이 최대 2초 TTL로만 갱신된다. 다시 켜면 앱이 시작할 때 `enable_availability_tracking()`으로 켠다.

### DB 함수의 현재 정의

여러 마이그레이션이 같은 함수를 `CREATE OR REPLACE`로 다시 정의한다. 동작을 확인하거나 고칠 때는 아래 `현재 정의` 파일을 기준으로 한다. 이미 적용된 마이그레이션은 수정하지 않고, 바꿀 때는 새 마이그레이션에서 다시 정의한다.

| 함수 | 현재 정의 | 이전 정의 |
| --- | --- | --- |
| `guard_waiting_intake_day_activation` | V43.2 | - |
| `capture_reservation_availability` | V44 | - |
| `capture_store_availability` | V44 | - |
| `dirty_reservation_interval` | V44 | - |
| `enable_availability_tracking` | V47 | - |
| `take_waiting_registration_slot` | V48 | - |
| `enable_waiting_intake` | V49 | - |
| `guard_waiting_registration_route` | V49 | V43.3, V46 |
| `guard_waiting_slot` | V49 | V48 |
| `open_waiting_intake_day` | V49 | - |
| `retire_waiting_intake` | V49 | V43.3, V46 |
| `waiting_ledger_route` | V49 | - |
| `waiting_policy_capacity` | V49 | - |
| `waiting_slots_required` | V49 | - |
| `append_fresh_waiting_receipts` | V52 | - |
| `reflect_restaurant_member_activity` | V52 | - |
| `set_receipt_member_active` | V52 | - |
| `append_regular_open_receipts` | V54 | V53 |
| `dirty_availability` | V55 | V44, V45, V50, V51 |

## 호스트 구성

설계 구성은 A에 비영속 캐시와 Sentinel 1, B에 대기열 주 노드와 Sentinel 2, C에 복제 노드와 Sentinel 3이다. B와 C는 AOF everysec, Sentinel 정족수는 2다. 세 호스트는 서로의 사설 주소로 접근할 수 있어야 한다. 각 호스트에서 `CT_DATA_ROLE`을 `cache`, `primary`, `replica`로 각각 정하고 `CT_PRIVATE_BIND`, `CT_PRIVATE_ANNOUNCE`, `CT_INITIAL_QUEUE_HOST`, `CT_REDIS_SECRET_FILE`을 지정한다. 데이터 포트는 6379, Sentinel 포트는 26379다. 승격 뒤에도 마지막 역할 및 설정을 읽도록 데이터 노드와 Sentinel 설정은 쓰기 가능한 볼륨에 둔다. [호스트별 Compose](../infra/redis/compose.yaml)

초기 검증은 앱·PG·발생기를 Mac mini에, Redis VM 세 대를 MacBook에 두었다. 최종 검증은 Mac mini 사설 가상망에 앱·PG VM 한 대, 발생기 VM 한 대, 서로 다른 커널과 디스크를 가진 Redis VM 세 대를 두고 진행했다. 대기열 주 노드 VM을 강제 종료해 두 Sentinel의 승격과 이전 주 노드의 복제 재가입을 확인했다. 캐시 VM 전체를 종료한 동안에도 웨이팅 번호를 발급했다. 물리 호스트 전원 상실에 대한 격리는 운영 배치에서 확인할 사항이다. [초기 검증](../work-log/2026-11-22-redis-product.md) · [최종 검증](../work-log/2026-11-23-redis-pr-fixes.md#장애와-근거-보관)

## 로컬 재현

전용 작업트리의 저장소 루트에서 실행한다. Java 21, Go, Python 3.10 이상과 로컬 Docker Desktop `desktop-linux` 컨텍스트, 로컬 이미지 `postgres:16`, `eclipse-temurin:21-jre`, `redis:7-alpine`을 사용한다. PG는 루프백 55486, 임시 앱은 18681~18683을 쓴다. 도구는 소유 라벨·컨테이너 ID·포트를 대조하고 난수 네트워크에 합성 fixture·회차별 DB를 만든다. 보관된 원시 자료와 기존 실험 DB가 있는 트리는 새로 초기화하지 않는다.

```sh
./gradlew bootJar
python3 tools/redis-product/harness/lab.py init
python3 tools/redis-product/redis_lab.py init
python3 tools/redis-product/default_group.py
python3 tools/redis-product/storage_recovery.py
python3 tools/redis-product/registration_slots.py
python3 tools/redis-product/check.py
python3 tools/redis-product/cache_edges.py
python3 tools/redis-product/rollout.py scenario
python3 tools/redis-product/redis_lab.py stop
python3 tools/redis-product/harness/lab.py stop
```

위 명령은 기능 경계만 확인한다. 소규모 HTTP 표본이 필요하면 중지 전에 `python3 tools/redis-product/campaign.py probe --apps 3 --arm both`를 한 번 실행한다. 완료 표본, 접근 로그, PG 장부·번호, 풀·락을 `build/intake-lab/raw/`의 같은 회차 폴더에서 대조한다. 전체 반복 캠페인은 별도 명령이다.

원시 자료 경로는 `CT_PRODUCT_RAW`로 지정할 수 있다. 테스트용 Docker 네트워크는 기존 네트워크와 겹치지 않는 서브넷을 사용하고 Redis와 Sentinel에 고정 IP를 부여한다. VM을 쓸 때는 권한을 제한한 로컬 JSON 파일(`cache_uri`, `queue_uri`, `sentinel_password`)을 `CT_PRODUCT_REDIS_ENDPOINTS`로 전달한다. 접속값을 로그나 Git에 넣지 않는다.

앱 3대의 1천·5천·1만 명/10초와 앱 1대·3대의 대표 오픈 1만 명/1초를 각각 세 번 확인하려면 `python3 tools/redis-product/suite.py run --core`를 사용한다. 같은 환경에서 `report --core`는 회차·응답별 표본과 분위수를, `gate --core`는 후보 기준 통과 여부를 출력한다. 검증한 JAR과 수집한 표본 수는 회차 원본에 남는다.

직접 가상망 구성에서는 `CT_PRODUCT_TOPOLOGY`에 전용 앱 VM·발생기 VM의 이름과 사설 주소가 담긴 manifest를 전달하고 `--core --network guest`를 사용한다. `CT_PRODUCT_AT_OPEN=true`로 영업 전 거절과 실제 개점 시각의 첫 전송을 검증한다. 다른 서울 날짜에는 `lab.py prepare-date`가 만든 이름을 `CT_PRODUCT_TEMPLATE`으로 지정한다. 재개·확대 판정은 보관한 JAR과 새 측정 JAR의 해시를 대조한다.

보관한 개별 HTTP와 PG 장부·실제 번호를 다시 대조할 때는 `python3 tools/redis-product/verify_trials.py <raw 디렉터리> --tag <campaign> --jar <SHA-256> --output <결과.json>`을 사용한다. 이 명령은 서버를 시작하지 않고 회차별 전송 수·고객별 번호·접수/최종 분위수와 자원 설정을 다시 확인한다.

고부하 JVM 실행 예시는 [실행 스크립트](../infra/redis/run-burst-app.sh)에 있다. 한 앱당 기본값은 1 CPU·힙 256MiB·Hikari 4개·HTTP 연결 4,000개다. 한 대에서 3대와 같은 총 예산을 비교하려면 3 CPU·768MiB·12개·12,000개를 설정한다. 실제 cgroup 제한과 JVM 설정을 각각 확인한다. [성능 수정 및 검증](../work-log/2026-11-23-redis-pr-fixes.md)

### 가상 호스트 장애 재현

각각 별도 디스크를 가진 전용 Linux VM 세 대에 위 호스트 구성의 A·B·C 역할을 배치한다. 세 노드는 서로의 고정 사설 주소를 직접 사용할 수 있어야 한다. 이 시험은 각 게스트를 강제 종료한다. 측정기는 Lima 실험 인스턴스 이름(`ctr49-<임의의 16진수 6자>-a/b/c`)과 사전에 기록한 커널 부팅 ID를 대조한다.

1. 가상망에서 각 게스트에 `<인스턴스 이름>.test` 이름을 붙인다. 테스트 앱도 같은 이름으로 Redis에 접속한다. 서로 다른 장비 사이에서 터널을 사용할 때는 데이터 6379와 Sentinel 26379를 각각 전달한다. 주 노드는 B, 복제는 C, 캐시는 A에서 시작한다.
2. 빈 당일 장부를 가진 전용 fixture DB에 앱 세 대를 띄우고, 매장 1을 `SELECT enable_waiting_intake(1,current_date,16)`으로 켠다. 로컬 포트 세 개를 이 앱들에 연결한다. 합성 회원 600~603을 사용한다.
3. JSON manifest에 A·B·C 순서의 `names`, 제어 장비에서 Redis로 접속할 사설 IP 배열 `vz`, 각 게스트의 `/proc/sys/kernel/random/boot_id` 배열 `boot_ids`를 기록한다. Redis 암호는 별도 파일로 전달한다.
4. `python3 tools/redis-product/vm_failover.py --manifest <manifest.json> --password-file <별도 파일> --date <서울 내일 날짜> --ports 18791 18792 18793 --record <새 결과.json>`을 실행한다. 승격과 실제 번호 관측 시간은 강제 종료 명령을 시작한 때부터 측정한다. B의 복제 복귀와 A의 비영속 캐시 재시작을 확인하고, 마지막으로 장부·식당 번호·취소 행을 대조한다.
