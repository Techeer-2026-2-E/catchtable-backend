#!/bin/bash
# 예약 가능 조회 Redis 장애. lab 폴더에서: redis-outage/run.sh <jar> <switch> <apps 1|3> <refuse|pause> <회차>
#   보정: redis-outage/run.sh calibrate <jar> <apps>  (Redis 정상, 동시 50 닫힌 모델 15초 처리량)
# 조회 도착률은 work-log/329와 같은 1대 1,350/초, 3대 500/초(RATE로 바꿀 수 있다). 쓰기(선점→해제)는 초당 10건.
# 장애: refuse = redis-server 종료(포트 거절) 후 redis-server 재시작(빈 캐시), pause = docker pause 후 unpause.
set -euo pipefail
cd "$(dirname "$0")/.."
source ./lab.sh

k6run() { # <out> <mode> <rate> [vus]
  tool --name cth-k6 grafana/k6:0.54.0 run --quiet --no-summary --out "csv=$1/k6.csv.gz" \
    -e APPS=http://cth-lb -e STORE_MIN="$(psqlc cth_run -c "SELECT min(id) FROM store WHERE name LIKE 'lt-store-%'")" \
    -e CUST_MIN="$(psqlc cth_run -c "SELECT min(id) FROM member WHERE email LIKE 'cth-cust-%'")" \
    -e MODE="$2" -e RATE="$3" -e VUS="${4:-50}" -e WRITE_RATE=10 redis-outage/lt.js
}

if [ "$1" = calibrate ]; then
  jar=$2 n=$3 out=../results/redis-outage/raw/calibrate-$2-${3}app; rm -rf "$out"; mkdir -p "$out"
  base; redis_up; fresh redis-outage; apps "$jar" "$n" cth_run dev
  k6run "$out" calibrate 0; apps_down
  python3 redis-outage/analyze.py "$out" --calibrate; exit
fi

jar=$1 sw=$2 n=$3 case=$4 fail=${4%-hi} rep=$5
# -hi: 도착률 2배(1대 2,700/초, 3대 1,000/초 — 보정 처리량의 약 85~95%)와 조회 VU 200
rate=${RATE:-$([ "$n" = 1 ] && echo 1350 || echo 500)} vus=50
[ "$case" != "$fail" ] && { rate=$((rate * 2)); vus=200; }
out=../results/redis-outage/raw/$jar-$sw/${n}app-$case-r$rep; rm -rf "$out"; mkdir -p "$out"
base; redis_up; fresh redis-outage; apps "$jar" "$n" cth_run "$sw"
meta "$out" redis-outage "$jar" "$sw" "$n" "fail=$fail read_rate=$rate read_vus=$vus write_rate=10 rep=$rep" "$jar-$sw-${n}app-$case-r$rep"
set_run "$jar-$sw-${n}app-$case-r$rep"
# 0.2초마다 이 DB의 앱 연결 상태(앱 이름으로 걸러 표본 연결은 빼고 센다)
pg_sampler_start "$out/pg.txt" "SELECT extract(epoch FROM clock_timestamp()), count(*) FILTER (WHERE state='active'),
  count(*) FILTER (WHERE state<>'idle'), count(*) FROM pg_stat_activity WHERE datname='cth_run' AND application_name LIKE 'cth-app-%'"
k6run "$out" run "$rate" "$vus" > "$out/k6.log" 2>&1 &
k6=$!
until docker inspect -f '{{.State.Running}}' cth-k6 2>/dev/null | grep -q true; do sleep 0.1; done
python3 -c 'import time; print(time.time())' > "$out/k6_start_at"
sleep 26
python3 -c 'import time; print(time.time())' > "$out/fail_at" # 표본과 같은 절대 시각(초)
if [ "$fail" = refuse ]; then docker exec $RD pkill redis-server; else docker pause $RD >/dev/null; fi
sleep 30
python3 -c 'import time; print(time.time())' > "$out/restore_at"
if [ "$fail" = refuse ]; then redis_restart; else docker unpause $RD >/dev/null; fi
wait $k6 || echo "k6 exit=$?" >> "$out/meta.txt"
echo "end=$(date +%FT%T%z)" >> "$out/meta.txt"
for i in $(seq 1 "$n"); do
  for m in availability.cache.hit availability.cache.compute availability.cache.bypass availability.cache.busy availability.cache.join availability.cache.local.hit; do
    printf '%s %s %s\n' "$i" "$m" "$(actuator "$i" /actuator/metrics/$m | python3 -c 'import sys,json;print(json.load(sys.stdin)["measurements"][0]["value"])' 2>/dev/null || echo 0)"
  done
  docker logs cth-app-$i 2>&1 | grep -E "ERROR|WARN|OutOfMemory|Terminating" | tail -300 > "$out/app-$i.err.log" || true
  docker inspect -f "cth-app-$i running={{.State.Running}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}}" cth-app-$i >> "$out/apps-state.txt" 2>&1 || true
done > "$out/counters.txt"
pg_sampler_stop
apps_down
python3 redis-outage/analyze.py "$out"
