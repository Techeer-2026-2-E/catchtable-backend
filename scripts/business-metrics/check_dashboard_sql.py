#!/usr/bin/env python3
"""비즈니스 대시보드의 PostgreSQL 쿼리를 Grafana 매크로를 바꿔 실제 DB에서 실행해 본다.

읽기 전용 계정으로 실행하면 권한(grafana-reader.sql)까지 함께 확인된다.
  PSQL='docker exec -i <컨테이너> psql -U grafana_reader -d <테스트 DB>' \
    python3 scripts/business-metrics/check_dashboard_sql.py
운영 DB가 아니라 격리된 테스트 DB에서 실행한다 (docs/PROJECT.md#검증).
"""
import json
import os
import re
import shlex
import subprocess
import sys
import time
from pathlib import Path

DASHBOARDS = Path(__file__).resolve().parents[2] / "deploy/monitoring/grafana/dashboards"
PG_TYPE = "grafana-postgresql-datasource"


def expand(sql, span):
    """Grafana 매크로를 '지금부터 span 전까지' 기간으로 바꾼다."""
    start = f"(now() - interval '{span}')"
    sql = re.sub(r"\$__timeFilter\(([^)]+)\)", lambda m: f"({m[1]} >= {start} AND {m[1]} < now())", sql)
    return sql.replace("$__timeFrom()", start).replace("$__timeTo()", "now()")


def main():
    psql = shlex.split(os.environ.get("PSQL", "psql"))
    failures = 0
    for path in sorted(DASHBOARDS.glob("business-*.json")):
        board = json.loads(path.read_text(encoding="utf-8"))
        for panel in board["panels"]:
            span = {"3M": "3 months", "6M": "6 months"}.get(panel.get("timeFrom"), "30 days")
            for target in panel.get("targets", []):
                if target.get("datasource", {}).get("type") != PG_TYPE:
                    continue
                sql = expand(target["rawSql"], span)
                started = time.monotonic()
                run = subprocess.run(psql + ["-X", "-q", "-A", "-t", "-v", "ON_ERROR_STOP=1", "-c", sql],
                                     capture_output=True, text=True)
                elapsed = (time.monotonic() - started) * 1000
                rows = [line for line in run.stdout.splitlines() if line]
                ok = run.returncode == 0
                failures += not ok
                result = f"{len(rows)}행 {rows[0][:60] if rows else ''}" if ok else run.stderr.strip()
                print(f"{'OK  ' if ok else 'FAIL'} {elapsed:6.0f}ms {board['title']} / {panel['title']}: {result}")
    print(f"실패 {failures}건")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
