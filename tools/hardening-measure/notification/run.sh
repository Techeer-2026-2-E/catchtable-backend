#!/bin/bash
# 알림 측정. lab 폴더에서: notification/run.sh <jar> <switch> <apps 1|3> all <회차>
# 한 번 띄운 앱에서 다섯 장면을 차례로 돈다(매장마다 다른 고객이라 서로 섞이지 않는다).
#   connected-10 / connected-100 / connected-500 : 전원 접속, 앞 순번부터 호출(10·50·50건, 0.2초 간격)
#   churn-100 : 4~10초마다 끊고 3초 뒤 Last-Event-ID로 재접속, 50건을 0.4초 간격으로 호출
#   offline-100 : 아무도 접속하지 않은 채 50건 호출(실시간 유실과 웹 푸시·알림톡 대체를 본다)
set -euo pipefail
cd "$(dirname "$0")/.."
source ./lab.sh
jar=$1 sw=$2 n=$3 rep=$5
while :; do hm=$(TZ=Asia/Seoul date +%H%M); [ "$hm" -ge 2354 ] || [ "$hm" -le 0003 ] && { sleep 30; continue; }; break; done
out=../results/notification/raw/$jar-$sw/${n}app-r$rep; rm -rf "$out"; mkdir -p "$out"
base; fresh notification; apps "$jar" "$n" cth_run "$sw"
cp "switches/$sw.loadgen" "$out/" 2>/dev/null || true # 부하 생성기 추가 옵션(-ack)
meta "$out" notification "$jar" "$sw" "$n" "scenes=${SCENES:-connected-10 connected-100 connected-500 churn-100 offline-100} rep=$rep" "$jar-$sw-${n}app-r$rep"
set_run "$jar-$sw-${n}app-r$rep"
pg_sampler_start "$out/pg.txt" "SELECT extract(epoch FROM clock_timestamp()),
  coalesce(extract(epoch FROM clock_timestamp()-min(created_at)),0), count(*),
  (SELECT count(*) FROM pg_stat_activity WHERE datname='cth_run' AND state='active' AND application_name LIKE 'cth-app-%')
  FROM notification_job WHERE status IN ('PENDING','PROCESSING')"
# SCENES="connected-100 churn-100"처럼 주면 그 장면만 돈다(기본은 다섯 장면 모두)
scene() { # <이름> <매장> <인원> <호출> <간격> <mode>
  [ -z "${SCENES:-}" ] || [[ " $SCENES " == *" $1 "* ]] || return 0
  echo "$1 $(python3 -c 'import time;print(time.time())')" >> "$out/scenes.txt"
  tool eclipse-temurin:21-jre ./loadgen/loadgen notify -base http://cth-lb -store "$2" -owner "$2" -members $(($2*1000+1)) \
    -n "$3" -calls "$4" -interval "$5" -mode "$6" $(cat "switches/$sw.loadgen" 2>/dev/null) -out "$out/$1.jsonl" 2> "$out/$1.err" || echo "$1 loadgen exit=$?" >> "$out/meta.txt"
  echo "$1-end $(python3 -c 'import time;print(time.time())')" >> "$out/scenes.txt"
  sleep 3
}
scene connected-10 1 10 10 200ms connected
scene connected-100 2 100 50 200ms connected
scene connected-500 3 500 50 200ms connected
scene churn-100 4 100 50 400ms churn
scene offline-100 5 100 50 200ms offline
sleep 5 # 남은 작업이 끝나길 기다린다
pg_sampler_stop
psqlc cth_run -c "COPY (SELECT id, kind, member_id, store_id, event_type, status, result, attempt_count, recipients, sent_count,
    extract(epoch FROM created_at) AS created_epoch, extract(epoch FROM started_at) AS started_epoch, extract(epoch FROM finished_at) AS finished_epoch
  FROM notification_job ORDER BY id) TO STDOUT WITH CSV HEADER" > "$out/jobs.csv"
psqlc cth_run -c "COPY (SELECT member_id, status, attempt_count, extract(epoch FROM created_at) AS created_epoch FROM alimtalk_outbox ORDER BY id) TO STDOUT WITH CSV HEADER" > "$out/alimtalk.csv"
psqlc cth_run -c "COPY (SELECT member_id, count(*) AS n FROM notification GROUP BY member_id ORDER BY member_id) TO STDOUT WITH CSV HEADER" > "$out/inbox.csv" || true
for i in $(seq 1 "$n"); do # 앱이 측정 중 죽었는지(종료 코드, 메모리 초과)와 마지막 로그를 남긴다
  docker inspect -f "cth-app-$i running={{.State.Running}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}} finished={{.State.FinishedAt}}" cth-app-$i >> "$out/apps-state.txt" 2>&1 || true
  docker logs --tail 40 cth-app-$i > "$out/app-$i.tail.log" 2>&1 || true
done
for i in $(seq 1 "$n"); do docker logs cth-app-$i 2>&1 | grep -E "ERROR|WARN|OutOfMemory|Terminating" | tail -300 > "$out/app-$i.err.log" || true; done
apps_down
python3 notification/analyze.py "$out"
