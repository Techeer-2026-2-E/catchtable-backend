#!/bin/bash
# 이 맥북에서 실행한다. 저장소 루트 기준.
#   sync.sh jar <커밋> <이름>   커밋을 따로 풀어 bootJar를 만들고 Mac mini의 jars/<이름>.jar로 보낸다
#   sync.sh push               측정 도구·대시보드(CTH_DASH_REF, 기본 feat/hardening)·부하 생성기를 Mac mini로 보낸다
#   sync.sh pull               Mac mini의 results/를 이 맥북의 같은 경로로 가져온다
set -euo pipefail
ROOT=$(git rev-parse --show-toplevel); cd "$ROOT"
HOST=${CTH_HOST:-macmini}
EXP=orca/experiments/catchtable-hardening # 두 장비 모두 홈 아래 같은 경로
LAB=$EXP/lab

case "$1" in
  jar)
    commit=$(git rev-parse "$2^{commit}") name=$3 dir=/tmp/cth-build/$3
    rm -rf "$dir"; mkdir -p "$dir"; git archive "$commit" | tar -x -C "$dir"
    (cd "$dir" && ./gradlew --no-daemon -q bootJar -x test)
    ssh "$HOST" "mkdir -p $LAB/jars"
    scp -q "$dir"/build/libs/catchtable-0.0.1-SNAPSHOT.jar "$HOST:$LAB/jars/$name.jar"
    git log -1 --format='%H %s' "$commit" | ssh "$HOST" "cat > $LAB/jars/$name.commit"
    echo "jars/$name.jar <- $commit" ;;
  push)
    (cd tools/hardening-measure/loadgen && CGO_ENABLED=0 GOOS=linux GOARCH=arm64 go build -o loadgen .)
    ssh "$HOST" "mkdir -p $LAB/monitoring/dashboards $EXP/results"
    rsync -a --exclude jars --exclude state --exclude '*.go' --exclude go.mod tools/hardening-measure/ "$HOST:$LAB/"
    # 대시보드는 통합 브랜치(기본 feat/hardening)의 것을 쓴다. 기존 패널은 그대로이고 새 지표 패널만 늘어난다.
    git archive "${CTH_DASH_REF:-feat/hardening}" deploy/monitoring/grafana/dashboards | ssh "$HOST" "tar -x --strip-components 4 -C $LAB/monitoring/dashboards"
    rm -f tools/hardening-measure/loadgen/loadgen ;;
  pull)
    mkdir -p "$HOME/$EXP/results"
    rsync -a --update "$HOST:$EXP/results/" "$HOME/$EXP/results/" ;; # 이 맥북에서 고친 README 등 더 새 파일은 덮지 않는다
  *) echo "usage: sync.sh jar|push|pull" >&2; exit 2 ;;
esac
