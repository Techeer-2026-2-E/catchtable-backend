# 백엔드 시스템 지표 모니터링

로컬에서 JVM·커넥션 풀의 상태와 HTTP 지연을 함께 확인하고 같은 대시보드를 EC2에서 재사용하도록 구성했다. 기존 배포에 모니터링용 계정이나 포트 변경을 강제하지 않도록 선택형 [Compose 설정](../deploy/compose.monitoring.yml)을 추가했다. 활성화하면 관리 엔드포인트는 컨테이너 내부 8081로 이동한다. 설정과 접속 절차는 [배포 안내](../deploy/README.md#grafana-모니터링)에 있다.

## 로컬 검증 (2026-11-27)

- Docker Desktop에서 별도 Compose 프로젝트, PostgreSQL 16, Redis 7, 빈 Grafana·Prometheus 볼륨으로 시작했다. 앱 이미지 빌드와 `./gradlew bootJar`가 성공했다.
- `docker compose config --quiet`와 `promtool check config /etc/prometheus/prometheus.yml`이 통과했다. 내부 health는 UP, API 포트에서 `/actuator/prometheus`는 404였다. 격리된 Redis를 정지하자 내부 health가 HTTP 200과 DEGRADED를 반환했고, 다시 시작한 뒤 UP으로 복구했다.
- 격리된 DB에 기존 로컬 목 데이터를 넣고 카테고리·예약 가능 시간 조회 52건의 HTTP 200 응답을 확인했다. Grafana에 등록된 데이터 소스를 통해 대시보드의 실제 PromQL 10개를 조회했다. 지표 수집 상태는 1이었고 HTTP 요청량과 p95가 양수였다. GC가 발생하기 전 구간에는 GC 정지 시간 시계열이 비어 있었다.
- Prometheus와 Grafana 컨테이너를 재생성한 뒤 같은 시각의 10개 쿼리를 다시 조회해 각 측정값이 유지됐음을 확인했다.
- `./gradlew test --tests 'com.catchtable.global.redis.RedisHealthIndicatorTest' --tests 'com.catchtable.waiting.service.WaitingIntakeBatcherTest'`에서 5개 테스트가 통과했다. 검증 범위는 로컬 패키징·선택 테스트·지표 수집과 조회다. 전체 테스트와 CI·EC2 배포는 별도다.

## 2026-11-30 재검증

`origin/dev`의 `c0b7810`을 기능 브랜치에 병합했다. Docker Desktop에 별도 Compose 프로젝트를 만들고 PostgreSQL 16의 앱 DB와 테스트 전용 `catchtable_test`를 분리했다.

| 검사 | 명령과 결과 |
| --- | --- |
| 구성·빌드 | 기본 Compose와 모니터링 파일을 합친 구성 각각에서 `docker compose config --quiet` 통과. `./gradlew bootJar`와 Compose 앱 이미지 빌드 성공. |
| 관련 회귀 | `./gradlew test --rerun-tasks --tests '*RedisHealthIndicatorTest' --tests '*WaitingIntakeBatcherTest' --tests '*WaitingDispatchOutageTest'` 7개 통과. |
| 모니터링 OFF | 앱의 공개 포트에서 `/actuator/health` 200 UP, `/actuator/prometheus` 404. |
| 모니터링 ON | 공개 포트에서 위 두 경로 모두 404. 내부 `app:8081`에서는 health와 Prometheus 지표를 조회했다. Redis 정지·복구 시 health는 200을 유지하며 UP → DEGRADED → UP으로 바뀌었다. |
| 수집·대시보드 | 컨테이너에서 `promtool check config /etc/prometheus/prometheus.yml` 통과. 카테고리 조회 후 Grafana에 등록된 10개 패널의 쿼리를 저장소 JSON과 대조하고 Grafana 데이터 소스를 통해 모두 유한한 값을 조회했다. 수집 상태 1. |

**헬스체크 사용처.** 배포 Compose의 PostgreSQL·Redis와 CI 서비스는 `pg_isready`와 `redis-cli ping`을 사용한다. 루트 Compose도 PostgreSQL을 직접 검사한다. 앱 Dockerfile과 CI에는 공개 앱 health URL에 의존하는 배포 단계가 없다. `docs/PROJECT.md`의 기본 로컬 실행, `scripts/payment-isolation/run.py`, `tools/redis-product/{campaign.py,check.py,harness/lab.py}`의 격리 실행은 각각 기존 앱 포트를 사용한다. `WaitingDispatchOutageTest`는 MockMvc로 응답 계약을 검증한다. `docs/OPEN_ITEMS.md`와 `docs/redis-product.md`는 Redis 상태의 의미를 설명한다.

외부에서 공개 URL을 점검하는 환경은 모니터링을 켜기 전에 점검 위치 또는 프록시를 준비해야 한다. [배포 안내](../deploy/README.md#grafana-모니터링)에 내부 점검과 외부 헬스체크 전용 경로의 전환 방법, EC2 키를 사용하는 SSH 터널 예제를 보완했다. 실제 EC2의 감시 설정·SSH 연결·프록시 동작은 이번 로컬 검증 범위 밖이다.

**후속 대시보드.** Grafana는 데이터 소스 설정 디렉터리와 대시보드 JSON 디렉터리를 각각 마운트한다. 후속 작업은 같은 경로에 별도 PostgreSQL 데이터 소스와 대시보드를 추가할 수 있다. 기존 Prometheus가 기본 데이터 소스이므로 새 대시보드에서 PostgreSQL의 고유 UID를 명시한다. 조회 전용 DB 계정의 권한과 비밀 주입은 해당 작업에서 검증한다.
