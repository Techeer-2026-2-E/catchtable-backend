#!/bin/bash
# 배치 뒤 요약 표와 패널을 만든다. lab 폴더에서: ./finalize.sh <topic> <variant 폴더 이름(<jar>-<switch>)...>
cd "$(dirname "$0")"
t=$1; shift
python3 report.py $t
for v in "$@"; do python3 dash.py $t ../results/$t/raw/$v/*/; done
