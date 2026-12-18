#!/bin/bash
# 측정 대기열. lab 폴더에서: nohup ./queue.sh &  (queue.txt의 첫 줄부터 하나씩 꺼내 실행하고, 비면 끝난다)
# 줄은 그대로 실행할 명령이다. 예: CASES="refuse-hi pause-hi" ./batch.sh redis-outage h-e7eea40 off
cd "$(dirname "$0")"
while line=$(head -1 queue.txt 2>/dev/null) && [ -n "$line" ]; do
  sed -i '' 1d queue.txt
  echo "$(date +%T) start $line" >> queue.log
  eval "$line"
  echo "$(date +%T) end $line" >> queue.log
done
