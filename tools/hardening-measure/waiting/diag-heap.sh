#!/bin/bash
# 힙 진단(전후 비교에 쓰지 않음). lab 폴더에서: waiting/diag-heap.sh <jar> <switch> <회차>
# 앱 1대, 1만/1초, 앱에 직접 전송. JDK 이미지로 띄워 2초마다 클래스 히스토그램을 남기고, 힙 부족이면 힙 덤프를 남긴다.
cd "$(dirname "$0")/.."
jar=$1 sw=$2 rep=$3 out=../results/waiting/raw/$1-$2/1app-open1s-r$3
dump=$PWD/../results/waiting/heapdumps/$jar-$sw-r$rep; mkdir -p "$dump"
( until docker exec cth-app-1 true 2>/dev/null && docker exec cth-app-1 jcmd 1 VM.uptime >/dev/null 2>&1; do sleep 1; done
  i=0; while docker exec cth-app-1 jcmd 1 GC.class_histogram > "$dump/hist.tmp" 2>/dev/null; do
    head -30 "$dump/hist.tmp" > "$dump/hist-$(printf %03d $i).txt"; i=$((i+1)); sleep 2; done ) &
sampler=$!
CTH_APP_IMAGE=eclipse-temurin:21-jdk CTH_DUMP_DIR="$dump" CTH_JAVA_OPTS="-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/dumps/heap.hprof" \
  CTH_BASE=http://cth-app-1:8080 CTH_NGINX_CONN=100000 waiting/run.sh "$jar" "$sw" 1 open1s "$rep"
kill $sampler 2>/dev/null; rm -f "$dump/hist.tmp"
run_id="$jar-$sw-1app-open1s-r$rep"
python3 - "$run_id" > "$dump/heap-max.txt" <<'PY'
import json, sys, urllib.parse, urllib.request
q = f'max_over_time(sum(jvm_memory_used_bytes{{job="catchtable-backend",area="heap",run="{sys.argv[1]}"}})[10m:1s])'
r = json.load(urllib.request.urlopen('http://127.0.0.1:19090/api/v1/query?' + urllib.parse.urlencode({'query': q})))['data']['result']
print('max_heap_used_bytes', r[0]['value'][1] if r else 'none')
PY
cat "$out/apps-state.txt" "$dump/heap-max.txt"; ls "$dump" | tail -3
