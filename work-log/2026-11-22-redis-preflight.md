# 예약 캐시·웨이팅 접수 구현 전 재검사

2026-11-22, 원격 `dev@1f51158fbfda6871737368242ba57318e25326f7` 기준. 사용자가 확정한 범위는 날짜별 공유 캐시와 다중 앱 웨이팅 제어다. 아래의 순번 소유자와 장부의 동시 실행 방식·수치는 구현 전 선택 사항이다. 대기열 Redis가 끊기고 PG가 정상일 때는 장부의 잔여 수용량 안에서 신규 수락을 계속하는 안부터 검증하기로 사용자가 선택했다. [Redis OFF 실측과 판정 자료](2026-11-22-redis-off-baseline.md)

## 현재 제품에서 지켜야 할 계약

| 경로 | 확인한 처리와 재현 근거 |
| --- | --- |
| 날짜별 가용성 | 서울 날짜 범위 검사 → 전날과 당일 영업 구간 → 슬롯 정렬·중복 제거 → 전체 슬롯 1회 수량 SQL. 수량 0인 유효 슬롯도 응답한다. `/tables`와 매장 상세는 첫 캐시에서 제외한다. [서비스](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/reservation/service/ReservationAvailabilityService.java) · [일괄 SQL](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/store/repository/StoreTableAvailabilityRepositoryImpl.java) · [Notion 조회 계약](https://app.notion.com/p/b2e48d76fa3283e9955581490b50dc86) |
| 조회 후 선점 | 매장 공유 잠금, 현재 시각 재검증, 만료 선점 정리, 후보 테이블 `FOR UPDATE OF st SKIP LOCKED`, PG 반개구간 `[시작,종료)` 중복 배제. 마지막 후보가 잠겨도 409다. 클라이언트는 `X-Member-Id`와 요청 인원·시작시각을 보내고 배정된 tableId를 응답에서 받는다. 자동 재전송은 이중 선점을 만들 수 있다. [선점 서비스](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/reservation/service/ReservationService.java) · [테이블 조회](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/store/repository/StoreTableRepository.java) · [V15 제약](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/resources/db/migration/V15__add_reservation_hold.sql) · [Notion 선점 계약](https://app.notion.com/p/1a248d76fa3282f2906c81e53a9261b8) |
| 웨이팅 | 매장 배타 잠금 → 서울 당일 활성 신청 확인 → 마감·영업·회원 검증 → 일자별 최대 번호+1 → 저장·이벤트·앞 팀 수 조회. 동일 인원 200은 마감 뒤에도 가능, 인원 충돌 409, 신규 201. 이벤트를 처리하는 동안 같은 업무 TX에서 모든 매장이 사용하는 SSE capacity 행도 잠근다. [신청 서비스](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/waiting/service/WaitingService.java) · [저널](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/notification/durability/WaitingSseJournal.java) · [Notion 웨이팅 계약](https://app.notion.com/p/fbf48d76fa3282e1a946818c8cba1f3d) |
| 취소·상세 | 회원 소유권과 웨이팅 행 잠금으로 처리한다. 재취소에서 이력·알림을 중복 발행하지 않는다. 취소 후 재신청은 새 번호를 받을 수 있다. `waitNumber`는 고정, `teamsAhead`는 현재 활성 팀 수에 따라 달라진다. [고객 컨트롤러](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/waiting/controller/UserWaitingController.java) · [웨이팅 테스트](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/test/java/com/catchtable/waiting/service/WaitingServiceTest.java) |

### 선착순을 어느 시점에 확정할지

**추천 후보는 같은 매장·접수일의 PG 장부 트랜잭션이 수락 순번을 확정하고 Redis가 처리 대상을 알려 주는 방식이다.** 수락 순서는 서버가 유효 신청을 영속적으로 받아들인 순서다. 클릭 시각·앱 도착 시각·HTTP 응답 도착 순서는 서로 다를 수 있다. 여유가 있을 때 즉시 번호를 돌려주는 경우도 같은 순번·워커 한도를 거쳐야 앞 대기표를 추월하지 않는다.

| 후보 | 얻는 점 | 필요한 비용 또는 증거 |
| --- | --- | --- |
| PG의 매장·일자별 카운터 행을 잠그고 순번 갱신·장부 추가를 한 트랜잭션에 커밋 | 롤백한 신청의 수락 순번은 공개되지 않는다. 다음 신청은 선행 커밋을 확인한 채 번호를 받는다. Redis를 비워도 장부만으로 재구성 가능 | 인기 매장의 접수 쓰기가 직렬화된다. 단건 커밋의 만 명 수용 능력을 측정하고, 부족하면 유효 순서가 결정되는 경계를 명시한 짧은 일괄 커밋을 비교해야 한다 |
| Redis가 먼저 순번을 예약하고 PG가 확인 | 메모리에서 앞단 순서를 빨리 정할 수 있다 | 1번의 PG 쓰기가 지연되고 2번이 먼저 커밋할 수 있다. 1번이 중단됐는지 늦는지 구분할 영속 기록, 공백 처리, 세대와 구 주 노드 차단이 필요하다. TTL만 보고 후순번을 내보내면 나중에 살아난 1번과 역전 가능 |

PG의 단순 `nextval()`도 동시 트랜잭션의 커밋 순서를 보장하지 않는다. `SKIP LOCKED`로 같은 매장의 다음 **대기표**를 먼저 꺼내는 방식도 순서 보장에 맞지 않는다. 병렬 작업의 단위는 서로 다른 매장·일자다. DB에서 해당 매장의 선두를 확인하고, 워커 소유권이 바뀌면 오래된 워커가 후속 쓰기를 커밋할 수 없도록 세대/소유권을 같은 트랜잭션에서 검증하는 안을 비교한다. 전역 등록 한도는 프로세스별 동시성의 단순 합이 재시작·전환 때 잠시 초과할 수 있어, 만료된 임대와 이미 실행 중인 DB TX까지 포함해 검증해야 한다. [PostgreSQL 16 sequence 설명](https://www.postgresql.org/docs/16/functions-sequence.html)

### 중간 실패와 재시도에 대한 검증 명세

| 끊는 지점 | 고객에게 보일 수 있는 상태 | 최소 경로에서 대조할 것 |
| --- | --- | --- |
| Redis만 기록, PG 커밋 실패·미확정 | 접수 성공 근거가 없다. 응답이 모호하면 같은 키로 결과 확인 | PG에 없는 Redis 항목은 번호를 만들 수 없다. 반대로 PG 커밋 여부가 불명일 때 실패로 단정해 새 키를 발급하면 안 된다 |
| PG 커밋 후 Redis 통지 전 앱 종료 | 장부에 대기표와 원래 순번이 있다 | 미완료 행 재탐색으로 통지 누락 복구. 뒤 표의 통지가 먼저 와도 선행 표부터 처리. 커밋 후 단발 콜백만 두면 앱 종료 시 통지를 잃는다 |
| 접수 응답 유실, 재시도는 다른 앱으로 도착 | 같은 회원·같은 키는 원래 대기표, 순번과 최종 결과 | 키 ↔ 회원·매장·접수일·인원 결합 검증. 같은 회원·다른 키의 활성 중복도 원자적으로 방지. 같은 키·다른 본문은 충돌. 기존 표에 합쳐진 다른 키도 다음 재시도에서 같은 표로 복구하도록 매핑 수명 결정 |
| 워커가 번호를 DB에 커밋한 후 완료 통지 유실 | 실제 번호가 이미 있다 | 장부와 실제 waitingId 결합, 중복 등록 방지 제약과 같은 TX의 상태 전이. 재시작은 기존 번호로 완료. 단순 활성 신청 검색만 두면 나중에 취소된 건을 재등록할 수 있다 |
| 취소와 등록이 경합, 취소 응답 유실 | 처리 전 철회 또는 ‘취소 요청됨’ | 취소 의사를 PG에 먼저 커밋하고 장부 상태를 잠금 하에 분기. 처리 중이면 의사를 유지하고 등록 커밋 또는 롤백을 대조. 기존 본인 취소 가능 상태·이력·알림의 멱등성을 유지하고 최종 결과를 표시 |
| 23:59:59 수락, 다음 날 워커·재시도, 그 사이 접수 마감 | 같은 키는 원래 날짜·순번으로 추적 | 키 조회를 오늘 날짜로만 좁히면 응답 유실 뒤 새 날에 또 접수된다. 접수일과 당시 유효성 근거를 저장하고 번호 발급·매장/일자 라우팅에 전달한다. 현행 `createWaiting`은 처리 당시 날짜와 영업 상태를 다시 읽으므로 그대로 재호출하면 날짜·마감 의미가 바뀐다. 새 날의 **새 키**는 새 날짜의 정책을 적용 |
| Sentinel 승격, AOF 재생 또는 데이터 노드 동시 손실 | 원래 수락 표와 취소 의사는 PG로 조회 가능해야 한다 | 워커 일시 중단 → 승격 세대 확인·이전 워커 차단 → PG의 수락/취소/이미 등록된 결과 대조 → 매장별 미완료 선두부터 재개. 재생된 오래된 Redis 항목의 이중 발급·철회된 표의 부활을 차단 |

기존 201은 실제 등록 완료, 200은 동일 활성 건 재조회다. 아직 번호가 없는 수락에는 예를 들어 202와 대기표 ID·상태 URL·다음 조회 간격을 주는 안이 가능하다. 새로고침과 다른 앱 접속은 같은 표를 읽는다. 폴링 지연과 최초 클릭부터 실제 번호가 포함된 상태 응답까지의 지연을 따로 남긴다. 재시도 키 보존 기간은 자정과 장애 복구 기간을 포함해야 하며 구체 기간은 미정이다. 아직 위 비동기 API·장부·클라이언트 폴링은 구현하지 않았다.

### 대기열 Redis 장애 중 신규 수락

- **후보 A**는 PG 장부와 잔여 수용량을 확인할 수 있으면 같은 영속 경로로 신규 접수를 계속한다. 정상 오픈 때의 고객 경험을 지키는 장점이 있다. 장애 중 미완료가 늘고 신규 장부 쓰기와 기존 고객의 조회·취소가 같은 PG에 몰린다. 잔여 한도 예약·재시도 중복 제거·PG 보호 예산과 복구 속도 실측이 선행돼야 한다.
- **후보 B**는 복구 중 신규 접수를 일시 제한하고 기존 키 조회·취소를 PG로 계속 제공한다. 부하를 예측하기 쉽다. 여유가 있어도 새 고객에게 재시도를 안내하는 장애 모드를 제품에서 명시적으로 허용해야 한다.
- 사용자는 A를 우선 검증하기로 선택했다. DB 보호 한도와 복구 속도는 서로 다른 실험에서 측정한다. 실제 배포 수치·운영 전환과 B의 제품 적용은 결정하지 않았다. 어느 안이든 같은 키의 기존 접수부터 확인한다. PG 커밋 확인에 실패한 경우 성공으로 표시하지 않고 같은 키로 다시 확인하도록 한다. 캐시 Redis만 장애일 때는 정상인 대기열을 중단할 이유가 없다.

## 캐시 경계와 실패 재검사

| 상황 | 구현 후보와 회귀 검증 |
| --- | --- |
| 옛 계산이 늦게 끝남 | 조회 전에 매장·날짜 버전을 읽고 앱 내부 병합 키와 Redis 쓰기 키에 끝까지 같은 값을 사용한다. `read(v1) → DB 읽기 지연 → write TX commit → invalidate(v2) → 옛 응답 publish(v1)` 순서를 강제로 만들고 새 조회가 v2 데이터만 읽는지 확인한다. 이미 진행 중인 요청이 옛 스냅샷을 받는 문제까지 막으려면 반환 직전 버전 재확인 비용을 별도로 검토한다 |
| 표식 만료·eviction·재시작 | 표식 누락을 고정 0/1로 초기화하면 살아 있는 옛 슬롯이나 늦은 쓰기가 재노출될 수 있다. 후보는 매번 새 임의 세대를 원자적으로 설치하고 경쟁 시 이긴 값을 읽는 방법, 또는 PG의 영속 세대를 이용하는 방법이다. 재연결 때 과거 표식 자체가 살아 돌아오는 경우까지 대비해 새 namespace 전환이나 미반영 무효화 재생 후 캐시를 열어야 한다. TTL 2초를 표식 TTL로 재사용하지 않는다 |
| 커밋과 무효화 간 실패 | 롤백은 무효화를 발행하지 않는다. 커밋 이후 Redis 오류·프로세스 종료는 재시도 가능한 무효화 또는 새 세대로 복구한다. 정상 경로에서도 커밋–무효화 사이의 짧은 stale read는 가능하다. 조회 시작 때 확보한 마감 시각을 절대 만료로 쓰고 계산 중 만료된 결과는 저장하지 않아 늦은 쓰기가 2초의 수명을 다시 얻지 않게 한다 |
| 자정·슬롯 마감·자연 만료 | 서울 자정과 **다음으로 목록이 변할 슬롯 마감**에 만료시킨다. 기존 마감 정각은 포함하며 직후는 제외한다. 자정 이후 전날 조회 키는 범위 오류가 돼야 한다. 유효 선점은 스케줄러가 도착하기 전에도 논리적으로 만료되며 승인 보호/격리는 만료 후에도 점유한다. 자연 만료도 정확히 맞출지(보호 없는 가장 이른 만료를 함께 읽기), 최대 2초의 수량 지연을 허용할지 구분해 검증한다 |
| 예약·설정 변경 범위 | 예약/선점 생성·해제, 고객/점주 취소, 환불 완료에 따른 취소, 변경 전후의 테이블·시간, 승인 보호·해제·격리, 만료 정리 경로를 점검한다. 새 슬롯의 이용구간이 바뀐 점유구간과 **겹치는 모든 시작일**을 무효화한다. 종료 시각에 맞닿기만 한 슬롯은 겹치지 않는다. 테이블 생성·활성·인원 범위, 예약 정책(기간·간격·이용시간·마감), 주간/특정일 영업·브레이크·특정일 삭제 복귀도 포함한다. 전체 영업일 변경은 매장 세대 갱신 등의 상위 무효화가 안전하다. 날짜를 이동하면 양쪽 기간의 모든 인원 키에 적용한다 |
| Redis 장애 시 DB 우회 | 동일 키의 대표 요청만 연결 취득 **앞**에서 앱별 허가를 점유한다. 서비스 클래스가 `@Transactional(readOnly=true)`라 프록시 진입 후 취득하면 이미 연결을 쓸 수 있다. 캐시 조율을 트랜잭션 바깥, 대표 요청의 DB 계산을 기존 트랜잭션 안에 두고 포화 시 추가 DB 접근 없이 503+재시도 안내를 확인한다. 로컬 응답 사본은 사용하지 않는다. 동일 키를 오래 기다리는 follower의 타임아웃·예외·허가 반환, Redis I/O 타임아웃, 3앱 병합 상한도 검증한다 |

서비스별 근거는 [점주 변경](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/reservation/service/OwnerReservationService.java), [결제 결과의 점유 처리](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/reservation/service/ReservationPaymentService.java), [환불 뒤 취소](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/reservation/service/ReservationRefundExecutionService.java), [테이블 설정](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/store/service/StoreTableService.java), [예약 정책](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/store/service/ReservationPolicyService.java), [특정일 설정](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/main/java/com/catchtable/store/service/SpecialBusinessDayService.java), [기존 고정 Clock 경계 테스트](https://github.com/Techeer-2026-2-E/catchtable-backend/blob/1f51158fbfda6871737368242ba57318e25326f7/src/test/java/com/catchtable/reservation/service/ReservationAvailabilityBatchTest.java)에 있다.

## 장애 영역과 매장별 전환

캐시 전용 비영속 Redis 1개, 대기열 주·복제 각 1개(AOF everysec), 대기열 Sentinel 3개를 구분한다. Sentinel 과반수와 비동기 복제만으로 이미 응답한 쓰기의 보존은 보장되지 않는다. 서울 접수일 장부의 복구 순서가 필요한 이유다. 로컬 Mac과 SSH로 접속되는 Mac mini는 각각 다른 모델의 장비임을 읽기 전용으로 확인했다. 독립된 제3호스트와 세 장비의 전원·네트워크 장애 영역은 미확인이다. 이 기준선에서는 한 Docker Desktop VM만 사용했다. [Redis Sentinel 공식 문서](https://redis.io/docs/latest/operate/oss_and_stack/management/sentinel/)

제품 검증에서는 캐시 프로세스만 종료, 대기열 주 장애·승격, 복제와 AOF에 없는 마지막 접수, 취소 커밋 직후 장애, PG 중단을 각각 주입한다. 한 장비에서 컨테이너를 내리는 결과는 프로세스 장애로 기록한다. 독립 호스트 격리를 주장하려면 A(캐시+S1), B(대기열 주+S2), C(대기열 복제+S3) 같은 실제 배치에서 한 장애 영역을 잃고 나머지 기능과 기존 대기표를 검증한다.

전환은 한 매장·서울 접수일에 한 버전의 경로만 허용한다. 실제 제품을 구현한 뒤 **스크립트가** A만 새 경로/B는 기존 → 다음 접수일 확대 → 복귀를 실행한다. 드레인 중 기존 표의 조회·취소는 계속 열고 마지막 장부·등록·취소 대조가 끝난 뒤 기존 신규 경로를 연다. 세 앱 간 경로 불일치, 미해결 수락, 중복·역전·유실, 목표 유입 미달이 나오면 자동 판정으로 확대를 중단한다. 운영에서 다음 매장을 활성화하는 결정은 별도다.
