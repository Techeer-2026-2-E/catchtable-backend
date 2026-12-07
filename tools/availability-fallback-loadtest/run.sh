#!/bin/bash
# 예약 가능 조회 Redis 장애 전후 비교. 자원은 모두 ctafg- 접두사와 ctafg=1 라벨을 붙이고 끝나면 이것만 지운다.
# 사용: 이 폴더를 측정 장비에 복사하고 jars/dev.jar, jars/after.jar를 둔다.
#   ./run.sh prepare → ./run.sh calibrate <1|3> → ./run.sh run <1|3> <dev|after> <refuse|pause> <초당 도착 수> → ./run.sh cleanup
#   python3 compare.py results <표.csv>. 근거와 결과: work-log/329-availability-fallback-guard.md
set -euo pipefail
export PATH=/opt/homebrew/bin:/usr/local/bin:$PATH
cd "$(dirname "$0")"
NET=ctafg-net; PG=ctafg-pg; RD=ctafg-redis
psqlc() { docker exec -i $PG psql -U catchtable -d "$1" -v ON_ERROR_STOP=1 -Atq "${@:2}"; }

up_base() {
  docker network inspect $NET >/dev/null 2>&1 || docker network create --label ctafg=1 $NET >/dev/null
  if ! docker inspect $PG >/dev/null 2>&1; then
    docker run -d --name $PG --label ctafg=1 --network $NET --cpus 2 --memory 2g --tmpfs /var/lib/postgresql/data \
      -e POSTGRES_USER=catchtable -e POSTGRES_PASSWORD=catchtable -e POSTGRES_DB=postgres -e TZ=Asia/Seoul postgres:16.4 >/dev/null
    until docker exec $PG pg_isready -U catchtable -q; do sleep 1; done; sleep 2
  fi
}

redis_up() {
  docker rm -f $RD >/dev/null 2>&1 || true
  # 셸이 PID 1이라 redis-server만 죽이면 컨테이너와 이름은 남고 포트는 거절한다(거절형 장애).
  docker run -d --name $RD --label ctafg=1 --network $NET --cpus 1 redis:7-alpine \
    sh -c 'redis-server --save "" --appendonly no & while :; do sleep 3600; done' >/dev/null
  until docker exec $RD redis-cli ping >/dev/null 2>&1; do sleep 0.2; done
}

# apps <jar> <db> <count>
apps_up() {
  local jar=$1 db=$2 n=$3 pool heap threads cpus mem
  if [ "$n" = 1 ]; then pool=12; heap=768m; threads=120; cpus=3; mem=2g; else pool=4; heap=256m; threads=40; cpus=1; mem=768m; fi
  for i in $(seq 1 "$n"); do
    docker run -d --name ctafg-app-$i --label ctafg=1 --network $NET --cpus $cpus --memory $mem -p 127.0.0.1:1869$i:8080 \
      -v "$PWD/jars/$jar.jar:/app.jar:ro" -e TZ=Asia/Seoul -e MALLOC_ARENA_MAX=2 \
      -e DB_HOST=$PG -e DB_PORT=5432 -e DB_NAME=$db -e DB_USERNAME=catchtable -e DB_PASSWORD=catchtable \
      -e SPRING_DATASOURCE_URL="jdbc:postgresql://$PG:5432/$db?ApplicationName=ctafg-app-$i" \
      -e SPRING_DATASOURCE_HIKARI_MAXIMUMPOOLSIZE=$pool -e SERVER_TOMCAT_THREADS_MAX=$threads \
      -e SERVER_TOMCAT_MAXCONNECTIONS=12000 -e SERVER_TOMCAT_ACCEPTCOUNT=4096 \
      -e AVAILABILITY_CACHE_ENABLED=true -e AVAILABILITY_CACHE_URI=redis://$RD:6379/0 \
      -e WAITING_DISPATCH_ENABLED=true -e WAITING_DISPATCH_URI=redis://$RD:6379/1 \
      -e MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,metrics -e LOGGING_LEVEL_COM_CATCHTABLE=INFO \
      eclipse-temurin:21-jre java -Xms$heap -Xmx$heap -Xss512k -XX:+UseG1GC -XX:+ExitOnOutOfMemoryError -jar /app.jar >/dev/null
  done
  for i in $(seq 1 "$n"); do
    local t=0; until curl -fs http://127.0.0.1:1869$i/actuator/health >/dev/null; do sleep 1; t=$((t+1)); [ $t -lt 180 ] || { docker logs --tail 80 ctafg-app-$i; exit 1; }; done
  done
}

apps_down() { docker ps -aq --filter name=ctafg-app- | xargs -r docker rm -f >/dev/null; }

fresh_db() { psqlc postgres -c "DROP DATABASE IF EXISTS $1 WITH (FORCE)" -c "CREATE DATABASE $1 TEMPLATE ctafg_tpl"; }

prepare() {
  up_base; redis_up
  psqlc postgres -c "DROP DATABASE IF EXISTS ctafg_tpl WITH (FORCE)" -c "CREATE DATABASE ctafg_tpl"
  apps_up dev ctafg_tpl 1; apps_down
  psqlc ctafg_tpl < fixture.sql
  psqlc ctafg_tpl -c "SELECT min(id) FROM store WHERE name LIKE 'lt-store-%'" > store_min
  psqlc postgres -c "ALTER DATABASE ctafg_tpl WITH ALLOW_CONNECTIONS false"
}

app_urls() { local n=$1; seq 1 "$n" | sed 's#^#http://ctafg-app-#; s#$#:8080#' | paste -sd, -; }

k6run() { # <out dir> <mode> <apps> <rate>
  # 리눅스 호스트에서도 결과 폴더에 쓸 수 있게 호스트 사용자로 실행한다(이미지 기본 사용자 UID 12345).
  docker run --rm --name ctafg-k6 --label ctafg=1 --network $NET --cpus 2 --user "$(id -u):$(id -g)" -v "$PWD:/lt" -e APPS="$3" -e STORE_MIN="$(cat store_min)" \
    -e MODE="$2" -e RATE="$4" grafana/k6:0.54.0 run --quiet --no-summary --out csv=/lt/$1/k6.csv.gz /lt/lt.js
}

# calibrate <apps count>: Redis 정상, 동시 50 닫힌 모델로 처리량을 잰다(dev JAR).
calibrate() {
  local n=$1; local out=results/calibrate-$n; mkdir -p $out
  up_base; redis_up; fresh_db ctafg_run; apps_up dev ctafg_run "$n"
  k6run $out calibrate "$(app_urls "$n")" 0
  apps_down
  python3 analyze.py $out --calibrate
}

# run <apps count> <jar> <refuse|pause> <rate>
run() {
  local n=$1 jar=$2 fail=$3 rate=$4 out=results/$1app-$2-$3; rm -rf $out; mkdir -p $out
  up_base; redis_up; fresh_db ctafg_run; apps_up "$jar" ctafg_run "$n"
  echo "apps=$n jar=$jar fail=$fail rate=$rate sha=$(shasum -a 256 jars/$jar.jar | cut -c1-16) start=$(date +%FT%T%z)" > $out/meta
  # 0.1초마다 새 psql로 표본을 남긴다(별도 DB에 접속해 표본 연결 자신은 세지 않는다).
  docker exec $PG rm -f /tmp/ctafg-stop
  docker exec $PG sh -c 'while [ ! -f /tmp/ctafg-stop ]; do psql -U catchtable -d postgres -Atc "SELECT extract(epoch FROM clock_timestamp()),
      count(*) FILTER (WHERE state='"'"'active'"'"'), count(*) FILTER (WHERE state<>'"'"'idle'"'"'), count(*)
      FROM pg_stat_activity WHERE datname='"'"'ctafg_run'"'"' AND backend_type='"'"'client backend'"'"'"; sleep 0.1; done' > $out/pg.txt 2>/dev/null &
  local sampler=$!
  k6run $out run "$(app_urls "$n")" "$rate" &
  local k6=$!
  # k6 컨테이너가 실제로 시작된 뒤부터 잰다. 정상 구간(10~25초)과 장애 구간(27초~) 사이에 장애를 넣는다.
  until docker inspect -f '{{.State.Running}}' ctafg-k6 2>/dev/null | grep -q true; do sleep 0.1; done
  sleep 26
  python3 -c 'import time; print(time.time())' > $out/fail_at # 표본과 같은 절대 시각(초)
  if [ "$fail" = refuse ]; then docker exec $RD pkill redis-server; else docker pause $RD >/dev/null; fi
  wait $k6 || true
  for i in $(seq 1 "$n"); do
    for m in availability.cache.hit availability.cache.compute availability.cache.bypass availability.cache.busy availability.cache.join availability.cache.local.hit; do
      printf '%s %s %s\n' "$i" "$m" "$(curl -fs http://127.0.0.1:1869$i/actuator/metrics/$m | python3 -c 'import sys,json;print(json.load(sys.stdin)["measurements"][0]["value"])' 2>/dev/null || echo 0)"
    done
    docker logs ctafg-app-$i > $out/app-$i.log 2>&1 || true
  done > $out/counters.txt
  docker exec $PG touch /tmp/ctafg-stop
  wait $sampler 2>/dev/null || true
  docker unpause $RD >/dev/null 2>&1 || true
  apps_down
  python3 analyze.py $out
}

cleanup() {
  docker ps -aq --filter label=ctafg=1 | xargs -r docker rm -f -v >/dev/null
  docker network rm $NET >/dev/null 2>&1 || true
}

"$@"
