#!/bin/bash
# 웨이팅 폭주 측정. lab 폴더에서: waiting/run.sh <jar> <switch> <apps 1|3> <case> <회차>
#   case open1s : 한 매장 1만 명/1초, 한도 1만
#        spread10s : 한 매장 1만 명/10초, 한도 1만
#        limit  : 한 매장 1만 명/1초, 한도 3천(429 동작)
# 매장 2에는 폭주 3초 전부터 폭주 뒤 20초까지 초당 5건을 접수한다(다른 매장 영향).
set -euo pipefail
cd "$(dirname "$0")/.."
source ./lab.sh
jar=$1 sw=$2 n=$3 case=$4 rep=$5
case $case in
  open1s) users=10000 window=1s cap=10000 ;;
  spread10s) users=10000 window=10s cap=10000 ;;
  limit) users=10000 window=1s cap=3000 ;;
  *) echo "case?" >&2; exit 2 ;;
esac
# 접수일이 바뀌면 장부 날짜가 갈린다. 자정 앞뒤 6분에는 시작하지 않는다.
while :; do hm=$(TZ=Asia/Seoul date +%H%M); [ "$hm" -ge 2354 ] || [ "$hm" -le 0003 ] && { sleep 30; continue; }; break; done

out=../results/waiting/raw/$jar-$sw/${n}app-$case-r$rep; rm -rf "$out"; mkdir -p "$out"
base; fresh waiting; apps "$jar" "$n" cth_run "$sw"
psqlc cth_run -c "SELECT enable_waiting_intake(1,current_date,$cap), enable_waiting_intake(2,current_date,1000)" > "$out/enable.txt"
cp "switches/$sw.loadgen" "$out/" 2>/dev/null || true # 부하 생성기 추가 옵션(-sse, -ack)
meta "$out" waiting "$jar" "$sw" "$n" "case=$case users=$users window=$window capacity=$cap bg=store2 5/s rep=$rep loadgen=$(cat "switches/$sw.loadgen" 2>/dev/null) nginx_conn=${CTH_NGINX_CONN:-30000} base=${CTH_BASE:-http://cth-lb}" "$jar-$sw-${n}app-$case-r$rep"
set_run "$jar-$sw-${n}app-$case-r$rep"
pg_sampler_start "$out/pg.txt" "SELECT extract(epoch FROM clock_timestamp()),
  (SELECT count(*) FROM waiting_receipt WHERE store_id=1 AND status IN ('PENDING','PROCESSING')),
  (SELECT count(*) FROM waiting WHERE store_id=1 AND waiting_date=current_date),
  (SELECT count(*) FROM pg_stat_activity WHERE datname='cth_run' AND state='active' AND application_name LIKE 'cth-app-%')"
echo "load_start=$(date +%s)" >> "$out/meta.txt"
tool eclipse-temurin:21-jre ./loadgen/loadgen waiting -base ${CTH_BASE:-http://cth-lb} -store 1 -members 10001 -users $users -window $window \
  -bg-store 2 -bg-members 30001 -bg-rate 5 $(cat "switches/$sw.loadgen" 2>/dev/null) -out "$out/client.jsonl" 2> "$out/loadgen.err" || echo "loadgen exit=$?" >> "$out/meta.txt"
echo "load_end=$(date +%s)" >> "$out/meta.txt"
# 남은 표가 다 발급될 때까지 최대 120초 더 본다.
for _ in $(seq 1 120); do
  [ "$(psqlc cth_run -c "SELECT count(*) FROM waiting_receipt WHERE status IN ('PENDING','PROCESSING')")" = 0 ] && break; sleep 1
done
echo "receipts_drained=$(date +%s)" >> "$out/meta.txt"
# 알림 작업(W1 번호 발급 알림 등)이 남아 있으면 최대 60초 더 기다리고, 끝난 시각과 남은 수를 남긴다.
for _ in $(seq 1 60); do
  [ "$(psqlc cth_run -c "SELECT count(*) FROM notification_job WHERE status IN ('PENDING','PROCESSING')")" = 0 ] && break; sleep 1
done
echo "notify_drain_end=$(date +%s)" >> "$out/meta.txt"
psqlc cth_run -c "COPY (SELECT kind, coalesce(event_type,'') AS event_type, status, coalesce(result,'') AS result, count(*) AS n,
    count(*) FILTER (WHERE attempt_count > 1) AS retried,
    round(extract(epoch FROM max(finished_at)-min(created_at))::numeric,3) AS span_s
  FROM notification_job GROUP BY 1,2,3,4 ORDER BY 1,2,3,4) TO STDOUT WITH CSV HEADER" > "$out/notify-jobs.csv"
# 멈춤 진단용: 끝에 남은 DB 세션(트랜잭션 나이, 대기 이벤트, 쿼리 앞부분)과 앱 스레드 덤프(SIGQUIT → 표준 출력)
psqlc cth_run -c "COPY (SELECT application_name, state, wait_event_type, wait_event, round(extract(epoch FROM now()-xact_start)::numeric,1) AS xact_age_s,
    left(regexp_replace(query, '\s+', ' ', 'g'), 160) AS query FROM pg_stat_activity WHERE datname='cth_run' ORDER BY xact_start NULLS LAST)
  TO STDOUT WITH CSV HEADER" > "$out/pg-activity-end.csv" || true
stuck=$(psqlc cth_run -c "SELECT count(*) FROM waiting_receipt WHERE status IN ('PENDING','PROCESSING')")
pooled=0 # grep -c는 0건이면 종료 코드 1이라 set -e·pipefail에서 회차가 끝나지 않게 따로 센다
for i in $(seq 1 "$n"); do c=$(docker logs cth-app-$i 2>&1 | grep -c "Connection is not available" || true); pooled=$((pooled + ${c:-0})); done
if [ "$stuck" != 0 ] || [ "${pooled:-0}" != 0 ]; then # 접수표가 남았거나 풀이 고갈됐으면 스레드 덤프 3번(3초 간격)
  echo "stuck_receipts=$stuck pool_timeouts=$pooled" >> "$out/meta.txt"
  for k in 1 2 3; do for i in $(seq 1 "$n"); do docker kill -s QUIT cth-app-$i >/dev/null 2>&1; done; sleep 3; done
  # 가상 스레드 스택은 SIGQUIT 덤프에 없다. 앱 이미지(JRE)에 jcmd가 없어 같은 PID 공간의 JDK 컨테이너에서 붙는다.
  for i in $(seq 1 "$n"); do
    docker run --rm --label $LABEL --pid container:cth-app-$i eclipse-temurin:21-jdk \
      jcmd 1 Thread.dump_to_file -overwrite -format=json /tmp/vthreads.json > "$out/app-$i.vthreads.jcmd.log" 2>&1 &&
    docker cp cth-app-$i:/tmp/vthreads.json "$out/app-$i.vthreads.json" >> "$out/app-$i.vthreads.jcmd.log" 2>&1 || true
  done
  for i in $(seq 1 "$n"); do docker logs --since 15s cth-app-$i > "$out/app-$i.threads.log" 2>&1 || true; done
fi
pg_sampler_stop
psqlc cth_run -c "COPY (SELECT r.store_id, r.member_id, r.receipt_id, r.intake_sequence, r.status,
    extract(epoch FROM r.accepted_at) AS accepted_epoch, w.id AS waiting_id, w.wait_number, extract(epoch FROM w.created_at) AS issued_epoch
  FROM waiting_receipt r LEFT JOIN waiting w ON w.id=r.waiting_id ORDER BY r.store_id, r.intake_sequence) TO STDOUT WITH CSV HEADER" > "$out/receipts.csv"
psqlc cth_run -c "COPY (SELECT id, store_id, member_id, waiting_date, wait_number, status, extract(epoch FROM created_at) AS created_epoch
  FROM waiting ORDER BY store_id, wait_number) TO STDOUT WITH CSV HEADER" > "$out/waiting.csv"
for i in $(seq 1 "$n"); do # 앱이 측정 중 죽었는지(종료 코드, 메모리 초과)와 마지막 로그를 남긴다
  docker inspect -f "cth-app-$i running={{.State.Running}} exit={{.State.ExitCode}} oom={{.State.OOMKilled}} finished={{.State.FinishedAt}}" cth-app-$i >> "$out/apps-state.txt" 2>&1 || true
  docker logs --tail 40 cth-app-$i > "$out/app-$i.tail.log" 2>&1 || true
done
for i in $(seq 1 "$n"); do docker logs cth-app-$i 2>&1 | grep -E "ERROR|WARN|Exception|OutOfMemory|Terminating" | tail -200 > "$out/app-$i.err.log" || true; done
apps_down
python3 waiting/analyze.py "$out"
