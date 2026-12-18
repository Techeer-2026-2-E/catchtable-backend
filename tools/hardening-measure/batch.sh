#!/bin/bash
# 한 주제의 전 조건을 차례로 돈다. lab 폴더에서: ./batch.sh <topic> <jar> <switch> [apps...]
# 실패한 회차는 건너뛰지 않고 기록만 남기고 다음으로 간다(결과 폴더의 batch.log).
cd "$(dirname "$0")"
topic=$1 jar=$2 sw=$3; shift 3; ns=${*:-1 3}
log=../results/$topic/batch-$jar-$sw.log; mkdir -p "$(dirname "$log")"
case $topic in
  waiting) cases=${CASES:-"open1s spread10s limit"} ;;
  redis-outage) cases=${CASES:-"refuse pause"} ;; # 고부하: CASES="refuse-hi pause-hi"
  notification) cases="all" ;;
esac
for n in $ns; do for c in $cases; do for r in 1 2 3; do
  echo "$(date +%T) start $topic $jar $sw ${n}app $c r$r" >> "$log"
  if "$topic/run.sh" "$jar" "$sw" "$n" "$c" "$r" >> "$log" 2>&1; then echo "$(date +%T) ok" >> "$log"; else echo "$(date +%T) FAILED exit=$?" >> "$log"; fi
done; done; done
echo "$(date +%T) batch done" >> "$log"
