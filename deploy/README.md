# EC2 배포

EC2 한 대에서 백엔드·PostgreSQL 16·Redis 7을 Docker Compose로 띄운다. Grafana 모니터링과 OpenSearch 키워드 검색은 `.env`에서 골라 켠다. 프런트(Vercel)는 `/api` 요청을 이 서버의 80번 포트로 넘긴다.

> 로그인이 없다. `X-Member-Id` 헤더 값만으로 회원을 구분하므로 공개 주소에서는 누구나 다른 회원으로 요청할 수 있다. 시연용 데이터만 넣는다.

## 1. EC2 준비

| 항목 | 값 |
| --- | --- |
| AMI | Ubuntu 24.04 LTS |
| 유형 | 메모리 4GB 이상(예: `t3.medium`). 2GB 장비는 `.env`의 `JAVA_OPTS`로 힙을 줄인다 |
| 디스크 | gp3 20GB |
| 보안 그룹 | 22(SSH): 내 IP만, 80(HTTP): 0.0.0.0/0. 5432는 열지 않는다 |
| 탄력적 IP | 할당해서 연결. Vercel 설정에 이 주소를 쓰므로 바뀌면 안 된다 |

기본 실행 설정은 개점 부하 측정에서 목표를 통과한 값이다(힙 768MiB, 코드 캐시·직접 메모리 제한, Tomcat 연결 12,000·대기열 4,096, DB 연결 12). 측정에서는 1만 명이 1초에 신청해도 접수 응답 p95 0.5초 이내, 식당 번호 p95 30초 이내였다. 앱 3대로 나눈 측정에서 앱과 PostgreSQL의 메모리 합계는 최고 약 1.8GB였다. 이 compose로 3,000명이 1초에 신청했을 때는 앱 약 0.95GB, PostgreSQL 약 0.1GB, Redis 약 16MB였다. 앱 컨테이너는 2GB로 제한한다. 측정은 앱에 CPU 3개, PostgreSQL에 2개를 줬다. vCPU가 적은 장비에서는 접수 지연이 늘 수 있으니 실제 장비에서 다시 확인한다. [Redis 제품 경로](../docs/redis-product.md) · [측정 기록](../work-log/2026-11-23-redis-pr-fixes.md)

```bash
# Docker 설치
sudo apt-get update && sudo apt-get install -y docker.io docker-compose-v2 git
docker compose version   # 2.20 이상이어야 한다 (Redis를 선택 의존성으로 두는 required 옵션)
sudo usermod -aG docker $USER   # 다시 접속하면 sudo 없이 docker 사용

# 메모리가 4GB보다 작다면 스왑 2GB 추가
sudo fallocate -l 2G /swapfile && sudo chmod 600 /swapfile && sudo mkswap /swapfile && sudo swapon /swapfile
echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
```

## 2. 설정과 실행

```bash
git clone https://github.com/Techeer-2026-2-E/catchtable-backend.git
cd catchtable-backend/deploy
cp .env.example .env
nano .env    # DB_PASSWORD를 강한 값으로, Toss 키를 받았으면 TOSS_SECRET_KEY도
```

웹 푸시를 쓰려면 VAPID 키 쌍을 한 번 만들어 `.env`의 `WEBPUSH_VAPID_PUBLIC_KEY`·`WEBPUSH_VAPID_PRIVATE_KEY`에 넣는다. 키는 Node.js가 있는 PC에서 `npx web-push generate-vapid-keys`로 만든다(위 EC2 준비에는 Node.js가 없다). 푸시 서비스에서 발급받는 값이 아니다. 비공개키는 Git·채팅에 붙이지 않고 서버 `.env`와 팀 비밀 보관처에만 둔다. 키를 바꾸면 이전 키로 만든 브라우저 구독은 푸시 서비스가 거절(403)하므로 한 번 정한 키를 계속 쓴다. 비워 두면 웹 푸시만 꺼진다.

> 2026-12-02에 이 파일의 예시로 커밋된 키 쌍은 공개 저장소에 노출됐다. 그 키는 쓰지 않는다. 이미 서버 `.env`에 넣었다면 새 키 쌍으로 바꾼다. 확인 시점(2026-12-06) 프런트 `dev`에는 구독 코드가 없어 바꿔도 끊기는 구독이 없다.

### 데이터 넣기 (로컬 DB 그대로 옮기기)

공공데이터 매장·목 계정·데모 매장이 들어 있는 로컬 DB를 덤프해서 옮긴다. CSV 적재를 서버에서 다시 돌리지 않아도 된다.

```bash
# 로컬(PC)에서
docker exec catchtable-postgres pg_dump -U catchtable -d catchtable -Fc --no-owner --no-acl > catchtable.dump
scp -i 키.pem catchtable.dump ubuntu@<탄력적IP>:~/
```

```bash
# EC2에서 (deploy 폴더)
docker compose up -d postgres
docker compose exec -T postgres pg_restore -U catchtable -d catchtable --no-owner --no-acl < ~/catchtable.dump
docker compose up -d --build
```

덤프의 스키마가 최신보다 낮으면 앱이 시작할 때 Flyway가 남은 마이그레이션을 적용한다. 빈 DB로 시작하려면 복원을 건너뛰고 `docker compose up -d --build`만 실행한다.

### 기본 구성 확인

모니터링을 함께 실행하면 아래 Grafana 절의 내부 헬스체크 명령을 사용한다.

```bash
curl http://localhost/actuator/health          # {"status":"UP"}
docker compose logs -f app                      # 로그
```

PC에서 `http://<탄력적IP>/actuator/health`도 열리는지 확인한다. `DEGRADED`는 Redis에 연결할 수 없다는 뜻이다. 앱은 PostgreSQL만으로 계속 동작하므로 `docker compose logs redis`를 확인한다.

### Grafana 모니터링

Mac과 EC2에서 같은 대시보드를 사용한다. `deploy` 디렉터리에서 `.env`에 아래 값을 설정한다. 로컬에서 별도로 검증할 때는 고유한 `COMPOSE_PROJECT_NAME`(새 DB·지표 볼륨), `APP_IMAGE`(별도 앱 이미지 태그), `APP_PORT=127.0.0.1:18080`을 함께 지정한다. EC2에서 기존 데이터를 이어 쓰려면 기존 Compose 프로젝트 이름을 유지한다.

```dotenv
COMPOSE_FILE=docker-compose.yml:compose.monitoring.yml
GRAFANA_ADMIN_PASSWORD=<처음 로그인할 때 쓸 관리자 암호>
```

```bash
docker compose config --quiet
docker compose up -d --build
docker compose exec -T prometheus wget -qO- http://app:8081/actuator/health
```

모니터링을 켜면 공개 포트의 `/actuator/health`는 404가 되고, 8081은 Compose 네트워크 안에서만 접근할 수 있다. 기존 외부 감시가 이 URL을 사용한다면 서버에서 위 `docker compose exec` 명령을 실행하는 내부 점검으로 전환한다. 로드 밸런서처럼 외부에서 HTTP로 점검해야 한다면 전환 전에 같은 Compose 네트워크의 프록시에 헬스체크 전용 경로를 준비한다. 예를 들어 점검 주체만 접근하는 `/healthz`의 정확한 경로만 `http://app:8081/actuator/health`로 전달하고 전환 시 실제 점검 주체에서 응답을 확인한다. 8081과 다른 Actuator 경로는 내부에 둔다.

Redis 연결 장애 시 health는 HTTP 200과 `DEGRADED`를 반환한다. Redis 장애까지 구분하려면 응답 본문의 `status`를 확인한다. Prometheus의 `up`은 지표 수집 성공 여부를 나타낸다.

로컬에서는 [Grafana 대시보드](http://localhost:3000/d/catchtable-backend)에서 기본 관리자 계정으로 로그인한다. EC2에서는 PC에서 `ssh -i 키.pem -N -L 3000:127.0.0.1:3000 ubuntu@<EC2 주소>`로 연결한 후 같은 주소를 연다. Grafana는 루프백에 바인딩되고 Prometheus와 관리 포트는 Compose 내부에서 접근한다. Grafana 포트를 바꾸려면 `GRAFANA_PORT`를 설정한다.

[대시보드 JSON](monitoring/grafana/dashboards/)과 [데이터 소스](monitoring/grafana/provisioning/datasources/prometheus.yml)는 시작 시 자동으로 등록된다. 대시보드는 서비스(`backend.json`: API·기능별), JVM, 인프라, PostgreSQL, Redis 5개이며 핵심 패널만 둔다. 화면에서 고친 내용은 저장되지 않으므로 Export한 JSON으로 파일을 바꾼다. API 그래프는 SSE 구독을 제외한 완료 요청을 집계한다. 서비스 대시보드의 Notification 행은 알림 작업 적체·결과·전송 지연을 보여 준다(지표 정의는 [알림 작업 지표 기록](../work-log/2026-12-18-notification-job-metrics.md)). 요청이 없는 구간의 p95와 오류율, 아직 한 번도 발생하지 않은 기능별 카운터는 비어 있을 수 있다. Grafana와 Prometheus 데이터는 실행 환경별 Docker 볼륨에 보관된다.

서버·PostgreSQL·Redis 지표는 `node-exporter`, `postgres-exporter`(앱과 같은 DB 계정), `redis-exporter`가 수집한다. Docker Desktop에서 서버 지표는 Mac이 아니라 Docker의 Linux VM 값이다. 수집 대상 4개가 모두 `up`인지 아래 명령으로 확인한다.

```bash
docker compose exec -T prometheus wget -qO- 'http://localhost:9090/api/v1/targets?state=active' | grep -o '"health":"[a-z]*"'
```

#### 비즈니스 대시보드

예약, 결제, 웨이팅, 고객 지표를 보는 비즈니스 대시보드 5개도 함께 등록된다. 지표 정의는 [비즈니스 메트릭](../docs/business-metrics.md)에 있다. 이 대시보드는 PostgreSQL을 읽기 전용 계정 `grafana_reader`로 직접 조회한다. 처음 한 번 `deploy` 디렉터리에서 계정을 만들고, 같은 암호를 `.env`에 넣은 뒤 Grafana를 다시 띄운다.

```bash
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v reader_password="$1"' _ '<읽기 전용 암호>' < monitoring/grafana-reader.sql
```

```dotenv
GRAFANA_DB_PASSWORD=<읽기 전용 암호>
```

암호를 넣지 않으면 기술 지표 대시보드는 그대로 동작하고, 비즈니스 대시보드만 DB 연결 오류를 표시한다. 행사 기간이나 기능 배포일은 Grafana 그래프에서 주석으로 추가한다.

#### 시연 데이터로 비즈니스 대시보드 보기

시연 데이터(`scripts/business-metrics/seed_demo_data.sql`)는 이름에 demo가 들어간 빈 DB에서만 들어간다. 그래서 기존 스택에 넣지 않고 따로 띄운다. 운영·공용 DB에서는 실행하지 않는다.

- **별도 체크아웃에서 한다.** 운영 중인 `deploy/.env`를 덮어쓰거나 시연 값을 섞지 않도록, 저장소를 다른 폴더에 받아 그 `deploy`에서 `cp .env.example .env`부터 시작한다.
- `.env`에 `DB_PASSWORD`와 아래 값을 넣는다. 프로젝트 이름만 바꾸면 새 Grafana가 같은 3000 포트를 잡으려다 실패하므로 포트도 따로 정한다.

```dotenv
DB_NAME=catchtable_demo
COMPOSE_PROJECT_NAME=<고유 이름>
APP_PORT=127.0.0.1:18081
COMPOSE_FILE=docker-compose.yml:compose.monitoring.yml
GRAFANA_PORT=3001
GRAFANA_ADMIN_PASSWORD=<관리자 암호>
GRAFANA_DB_PASSWORD=<읽기 전용 암호>
```

```bash
docker compose up -d --build
docker compose exec -T prometheus wget -qO- http://app:8081/actuator/health    # {"status":"UP"} 뒤에 진행 (앱이 스키마를 만든다)
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB"' < ../scripts/business-metrics/seed_demo_data.sql
docker compose exec -T postgres sh -c 'psql -U "$POSTGRES_USER" -d "$POSTGRES_DB" -v reader_password="$1"' _ '<읽기 전용 암호>' < monitoring/grafana-reader.sql
```

- 데이터는 실행한 시각 기준 최근 180일과 최근 1시간이다. 시연 당일에 볼륨까지 지운 새 스택(`docker compose down -v`는 이 시연용 프로젝트에서만)으로 다시 넣는다.
- "비즈니스 5 운영 알림"의 웨이팅 신청 API p95는 DB가 아니라 실제 요청으로 그려진다. 보여 주려면 시연 전에 웨이팅 신청을 보내 둔다. 429·503 거절 수는 앱 지표가 들어오는데 거절이 없으면 0이다.

### Redis로 켜지는 기능과 알림톡

Redis는 항상 함께 뜬다. 예약 가능 시간 조회 캐시는 기본으로 켜져 있고 최대 2초 전 값을 줄 수 있다. Redis가 끊기면 앱 안의 최대 2초 사본과 DB 계산(연결 풀의 1/3까지)으로 응답한다. `AVAILABILITY_CACHE_STALE_ON_OUTAGE_ENABLED=true`(기본 꺼짐)면 장애 중에만 만료된 사본을 5초 더 응답해 최대 2초 + 5초 전 값이 될 수 있다. 끄려면 `.env`에 `AVAILABILITY_CACHE_ENABLED=false`를 넣는다. 웨이팅 장부 접수는 아래처럼 매장별로 켠다. [Redis 제품 경로](../docs/redis-product.md)

호출·재호출 알림톡은 기본이 모의 발송(`simulation`)이다. 외부로 보내지 않고 `alimtalk_outbox`에 결과만 남긴다. 끄려면 `ALIMTALK_ENABLED=false`를 넣는다. 실제 발송은 `ALIMTALK_MODE=solapi`와 `SOLAPI_*` 값을 모두 넣어야 하고, `SOLAPI_SENDER_NUMBER`까지 넣으면 알림톡 실패 시 문자로 대체 발송한다. 변수 설명은 [알림톡 연동 안내](../docs/frontend/feature-17-alimtalk.md)에 있다.

### 키워드 검색 (OpenSearch, 선택)

기본은 DB 검색(매장 이름 부분 일치)이다. 형태소 분석과 동의어("스파게티"로 파스타 매장 찾기)를 쓰려면 `.env`의 `COMPOSE_FILE` 끝에 `:compose.search.yml`을 붙인다. OpenSearch는 힙 512MB를 더 쓰므로 4GB 장비에서는 메모리를 확인한다.

```bash
docker compose up -d --build
docker compose exec -T opensearch curl -s http://localhost:9200/_cluster/health   # status가 green 또는 yellow일 때 진행
SEARCH_REINDEX=true docker compose up -d app    # 데이터를 넣은 뒤 한 번, 전체 재색인하며 시작
docker compose logs app | grep 재색인            # "매장 검색 재색인 완료"
```

이후 점주의 매장·메뉴 수정은 자동으로 반영된다. SQL이나 덤프 복원으로 데이터를 바꿨으면 재색인을 다시 한다. OpenSearch가 죽어 있으면 검색은 약 1초 뒤 DB 검색으로 대체된다.

### 웨이팅 장부 접수 켜기

Redis와 워커는 함께 뜨지만, 매장을 전환하기 전까지는 기존 웨이팅 흐름 그대로다. 전환한 매장은 신청에 `Idempotency-Key` 헤더가 필요하고 202 대기표를 돌려준다. 그래서 프런트가 [대기표 흐름](../docs/frontend/waiting-receipt-lifecycle.md)을 지원한 뒤에 켠다. 오늘 이미 기존 방식으로 웨이팅을 받은 매장은 다음 날부터 켤 수 있다.

```bash
# 매장 1을 오늘부터 미완료 1,000건 한도로 전환 (ENABLED / ALREADY_ENABLED / BLOCKED)
docker compose exec -T postgres psql -U catchtable -d catchtable -c "SELECT enable_waiting_intake(1, current_date, 1000)"
```

되돌리기는 [Redis 제품 경로](../docs/redis-product.md#접수와-복구)의 `retire_waiting_intake`를 따른다.

## 3. 업데이트·설정 변경

```bash
cd catchtable-backend && git pull
cd deploy && docker compose up -d --build app
```

`.env`만 바꿨다면 `docker compose up -d app`으로 다시 띄운다. DB 데이터는 `postgres-data` 볼륨에 남는다. `docker compose down -v`는 DB까지 지우므로 쓰지 않는다.

## 4. 백업

```bash
docker compose exec -T postgres pg_dump -U catchtable -d catchtable -Fc > ~/backup-$(date +%F).dump
```
