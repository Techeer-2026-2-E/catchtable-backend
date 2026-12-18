#!/bin/bash
# 고도화 전후 측정 환경. Mac mini에서 실행한다. 자원은 모두 cth- 접두사와 catchtable-hardening=measure 라벨을 붙이고 지울 때 이 라벨만 지운다.
# 사용법과 재측정 명령: README.md
set -euo pipefail
export PATH=/usr/local/bin:/opt/homebrew/bin:$PATH
cd "$(dirname "${BASH_SOURCE[0]}")"
LABEL=catchtable-hardening=measure
NET=cth-net PG=cth-pg RD=cth-redis LB=cth-lb
GRAFANA_PASSWORD=cth-local # 루프백에만 여는 실험용 Grafana
psqlc() { docker exec -i $PG psql -U catchtable -d "$1" -v ON_ERROR_STOP=1 -Atq "${@:2}"; }
run_d() { docker run -d --label $LABEL --network $NET "$@" >/dev/null; }

# 앱 자원(전후 같은 값). 1대: CPU 3, 메모리 2g, heap 768m, 풀 12, 스레드 120. 3대: 각 CPU 1, 768m, heap 256m, 풀 4(합계 12), 스레드 40.
# work-log/329와 같은 값이다. 스위치는 switches/<이름>.env로만 바꾼다.
# switches/<switch>.profile에 big이 있으면 앱 1대를 메모리 3g, heap 2g로 늘린다(1만 명 전원 SSE 조건용, 전후 모두 같은 프로필로 잰다).
app_profile() {
  if [ "$1" = 1 ]; then POOL=12 HEAP=768m THREADS=120 CPUS=3 MEM=2g; else POOL=4 HEAP=256m THREADS=40 CPUS=1 MEM=768m; fi
  if [ "$(cat "switches/${2:-none}.profile" 2>/dev/null)" = big ]; then
    [ "$1" = 1 ] || { echo "big 프로필은 앱 1대만" >&2; exit 2; }
    HEAP=2g MEM=3g
    export CTH_NGINX_CONN=100000 # 1만 SSE + 1만 접수(앞뒤 연결 4만)를 받도록 nginx 상한도 함께 올린다
  fi
}

base() {
  docker network inspect $NET >/dev/null 2>&1 || docker network create --label $LABEL $NET >/dev/null
  if ! docker inspect $PG >/dev/null 2>&1; then
    run_d --name $PG --cpus 2 --memory 2g --shm-size 256m --tmpfs /var/lib/postgresql/data \
      -e POSTGRES_USER=catchtable -e POSTGRES_PASSWORD=catchtable -e POSTGRES_DB=postgres -e TZ=Asia/Seoul postgres:16.4 \
      -c max_connections=200
    until docker exec $PG pg_isready -U catchtable -q; do sleep 1; done; sleep 2
  fi
  docker inspect $RD >/dev/null 2>&1 || redis_up
  docker inspect cth-pg-exporter >/dev/null 2>&1 || run_d --name cth-pg-exporter --cpus 0.2 --memory 64m \
    -e DATA_SOURCE_URI="$PG:5432/postgres?sslmode=disable" -e DATA_SOURCE_USER=catchtable -e DATA_SOURCE_PASS=catchtable \
    prometheuscommunity/postgres-exporter:v0.21.1
  docker inspect cth-redis-exporter >/dev/null 2>&1 || run_d --name cth-redis-exporter --cpus 0.2 --memory 64m \
    -e REDIS_ADDR=redis://$RD:6379 oliver006/redis_exporter:v1.99.0
  monitoring
}

redis_up() {
  docker rm -f $RD >/dev/null 2>&1 || true
  # 셸이 PID 1이라 redis-server만 죽이면 컨테이너는 남고 포트는 거절한다(거절형 장애). 복구는 redis_restart.
  run_d --name $RD --cpus 1 --memory 512m redis:7-alpine \
    sh -c 'redis-server --save "" --appendonly no --maxmemory 256mb --maxmemory-policy volatile-lru & while :; do sleep 3600; done'
  until docker exec $RD redis-cli ping >/dev/null 2>&1; do sleep 0.2; done
}
redis_restart() { docker exec -d $RD redis-server --save "" --appendonly no --maxmemory 256mb --maxmemory-policy volatile-lru; }

monitoring() {
  [ -f state/targets/app.json ] || set_run idle
  local dash=$PWD/monitoring/dashboards # sync.sh가 deploy/monitoring/grafana/dashboards를 복사한다
  docker volume inspect cth-prom-data >/dev/null 2>&1 || docker volume create --label $LABEL cth-prom-data >/dev/null
  docker inspect cth-prometheus >/dev/null 2>&1 || run_d --name cth-prometheus --network-alias prometheus --cpus 0.5 --memory 512m \
    -p 127.0.0.1:19090:9090 -v "$PWD/monitoring/prometheus.yml:/etc/prometheus/prometheus.yml:ro" -v "$PWD/state/targets:/etc/prometheus/targets:ro" -v cth-prom-data:/prometheus \
    prom/prometheus:v3.16.0 --config.file=/etc/prometheus/prometheus.yml --storage.tsdb.retention.time=60d
  docker inspect cth-renderer >/dev/null 2>&1 || run_d --name cth-renderer --cpus 2 --memory 1g -e AUTH_TOKEN=cth-local-render grafana/grafana-image-renderer:latest
  docker inspect cth-grafana >/dev/null 2>&1 || run_d --name cth-grafana --cpus 0.5 --memory 384m -p 127.0.0.1:13000:3000 \
    -e GF_SECURITY_ADMIN_PASSWORD=$GRAFANA_PASSWORD -e GF_RENDERING_SERVER_URL=http://cth-renderer:8081/render -e GF_RENDERING_RENDERER_TOKEN=cth-local-render \
    -e GF_RENDERING_CALLBACK_URL=http://cth-grafana:3000/ -e GF_DATE_FORMATS_DEFAULT_TIMEZONE=Asia/Seoul \
    -v "$PWD/monitoring/provisioning:/etc/grafana/provisioning:ro" -v "$dash:/etc/grafana/dashboards:ro" grafana/grafana:13.3.1
}

# set_run <id>: 이후 수집하는 모든 지표에 run=<id> 라벨을 붙인다(회차별 패널을 고르기 위해)
set_run() {
  mkdir -p state/targets
  local t='[{"targets": [%s], "labels": {"run": "%s"}}]'
  printf "$t" '"cth-app-1:8081", "cth-app-2:8081", "cth-app-3:8081"' "$1" > state/targets/app.json.tmp
  printf "$t" '"cth-pg-exporter:9187"' "$1" > state/targets/postgres.json.tmp
  printf "$t" '"cth-redis-exporter:9121"' "$1" > state/targets/redis.json.tmp
  for f in app postgres redis; do mv state/targets/$f.json.tmp state/targets/$f.json; done
  sleep 3 # file_sd 갱신(1초)과 첫 수집을 기다린다
}

# template <topic> <jar>: 주제별 fixture를 넣은 템플릿 DB. 앱 1대로 Flyway를 적용한 뒤 fixture를 넣는다.
template() {
  local topic=$1 jar=$2 db=cth_tpl_${1//-/_}
  base
  psqlc postgres -c "DROP DATABASE IF EXISTS $db WITH (FORCE)" -c "CREATE DATABASE $db"
  apps "$jar" 1 "$db" dev; apps_down
  psqlc "$db" < "$topic/fixture.sql"
  psqlc postgres -c "ALTER DATABASE $db WITH ALLOW_CONNECTIONS false"
}

fresh() { psqlc postgres -c "DROP DATABASE IF EXISTS cth_run WITH (FORCE)" -c "CREATE DATABASE cth_run TEMPLATE cth_tpl_${1//-/_}"; }

# apps <jar> <n> <db> <switch>: jars/<jar>.jar, switches/<switch>.env. 진단에서만 CTH_APP_IMAGE(JDK), CTH_JAVA_OPTS, CTH_DUMP_DIR을 쓴다. 앞단 nginx(cth-lb)는 매번 다시 만든다.
apps() {
  local jar=$1 n=$2 db=$3 sw=$4 i
  [ -f "jars/$jar.jar" ] || { echo "jars/$jar.jar 없음" >&2; exit 1; }
  [ -f "switches/$sw.env" ] || { echo "switches/$sw.env 없음" >&2; exit 1; }
  app_profile "$n" "$sw"; apps_down
  for i in $(seq 1 "$n"); do
    run_d --name cth-app-$i --cpus $CPUS --memory $MEM --sysctl net.core.somaxconn=4096 \
      -v "$PWD/jars/$jar.jar:/app.jar:ro" --env-file common.env --env-file "switches/$sw.env" \
      -e DB_HOST=$PG -e DB_PORT=5432 -e DB_NAME="$db" -e DB_USERNAME=catchtable -e DB_PASSWORD=catchtable \
      -e SPRING_DATASOURCE_URL="jdbc:postgresql://$PG:5432/$db?ApplicationName=cth-app-$i" \
      -e SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE=$POOL -e SERVER_TOMCAT_THREADS_MAX=$THREADS \
      ${CTH_DUMP_DIR:+-v "$CTH_DUMP_DIR:/dumps"} ${CTH_APP_IMAGE:-eclipse-temurin:21-jre} \
      java -Xms$HEAP -Xmx$HEAP -Xss512k -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError ${CTH_JAVA_OPTS:-} -jar /app.jar
  done
  for i in $(seq 1 "$n"); do
    local t=0
    until docker exec cth-app-$i bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081 && printf "GET /actuator/health HTTP/1.0\r\n\r\n" >&3 && grep -q "\"status\"" <&3' 2>/dev/null; do
      sleep 1; t=$((t+1)); [ $t -lt 240 ] || { docker logs --tail 80 cth-app-$i; exit 1; }
    done
  done
  lb "$n"
}

lb() {
  docker rm -f $LB >/dev/null 2>&1 || true
  mkdir -p state
  # CTH_NGINX_CONN: nginx 연결 상한(기본 30000). 진단에서만 올린다
  { sed '/#SERVERS#/,$d' monitoring/nginx.conf.tmpl | sed "s/worker_connections 30000/worker_connections ${CTH_NGINX_CONN:-30000}/"
    for i in $(seq 1 "$1"); do echo "    server cth-app-$i:8080 max_fails=0;"; done
    sed '1,/#SERVERS#/d' monitoring/nginx.conf.tmpl; } > state/nginx.conf
  run_d --name $LB --cpus 1 --memory 256m -p 127.0.0.1:18680:80 --ulimit nofile=200000:200000 \
    -v "$PWD/state/nginx.conf:/etc/nginx/nginx.conf:ro" nginx:1.29.3-alpine
  sleep 1; docker exec $LB nginx -t -q
}

apps_down() { docker ps -aq --filter label=$LABEL --filter name=cth-app- | xargs -r docker rm -f >/dev/null; docker rm -f $LB >/dev/null 2>&1 || true; }

# actuator <앱 번호> <경로>: 관리 포트(8081)는 밖에 열지 않으므로 컨테이너 안에서 읽는다
actuator() { docker exec cth-app-$1 bash -c 'exec 3<>/dev/tcp/127.0.0.1/8081; printf "GET '"$2"' HTTP/1.0\r\n\r\n" >&3; cat <&3' | sed '1,/^\r$/d'; }

# 측정용 도구 컨테이너(같은 네트워크): 부하 생성기 실행
tool() { docker run --rm --label $LABEL --network $NET --cpus 2 --memory 1g --ulimit nofile=65536:65536 --user "$(id -u):$(id -g)" \
  -v "$(dirname "$PWD"):/exp" -w /exp/lab "$@"; } # 결과(../results)도 같은 상대 경로로 쓴다

# pg_sampler <out file> <sql>: 0.2초마다 SQL 한 줄(별도 DB postgres에서 접속하지 않으면 cth_run 연결 수에 표본 자신이 들어가므로 SQL로 걸러낸다)
pg_sampler_start() {
  docker exec $PG rm -f /tmp/cth-stop
  docker exec $PG sh -c "while [ ! -f /tmp/cth-stop ]; do psql -U catchtable -d cth_run -Atc \"$2\"; sleep 0.2; done" > "$1" 2>/dev/null &
  echo $! > state/sampler.pid
}
pg_sampler_stop() { docker exec $PG touch /tmp/cth-stop; wait "$(cat state/sampler.pid)" 2>/dev/null || true; }

meta() { # meta <out> <topic> <jar> <switch> <apps> <extra> <run id>
  { echo "topic=$2"; echo "jar=$3"; cat "jars/$3.commit" 2>/dev/null | sed 's/^/commit=/'; echo "jar_sha256=$(shasum -a 256 "jars/$3.jar" | cut -c1-16)"
    echo "switch=$4"; sed 's/^/switch_env: /' "switches/$4.env"; echo "apps=$5"; app_profile "$5" "$4"
    echo "app_cpus=$CPUS app_mem=$MEM heap=$HEAP pool=$POOL threads=$THREADS pg=cpus2/mem2g redis=cpus1 lb=nginx cpus1"
    echo "host=$(hostname -s) cpus=$(docker info --format '{{.NCPU}}') docker_mem=$(docker info --format '{{.MemTotal}}')"
    echo "start=$(date +%FT%T%z)"; echo "run_id=$7"; echo "$6"; } > "$1/meta.txt"
}

cleanup() {
  docker ps -aq --filter label=$LABEL | xargs -r docker rm -f -v >/dev/null
  docker network rm $NET >/dev/null 2>&1 || true
  [ "${1:-}" = all ] && docker volume ls -q --filter label=$LABEL | xargs -r docker volume rm >/dev/null || true
}

if [ "${BASH_SOURCE[0]}" = "$0" ]; then "$@"; fi
