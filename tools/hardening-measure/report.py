"""주제별 회차 요약을 표로 모은다. lab 폴더에서: python3 report.py <topic>
→ ../results/<topic>/summary-runs.csv(회차마다 한 줄), summary.md(조건마다 세 회차의 중앙값과 최소~최대).
분위수는 회차 안에서만 계산하고 회차끼리 평균내지 않는다."""
import csv, glob, json, os, statistics, sys

topic = sys.argv[1]
root = f'../results/{topic}'


def g(d, path):
    for k in path.split('.'):
        if not isinstance(d, dict) or k not in d: return None
        d = d[k]
    return d


# (열 이름, summary.json 경로)
COLS = {
    'waiting': [('requests', 'burst.requests'), ('status', 'burst.status'), ('sent_within_window', 'burst.sent_within_window'),
                ('first_resp_p95_ms', 'burst.first_response_all.p95'), ('first_resp_p99_ms', 'burst.first_response_all.p99'),
                ('accepted_first_resp_p95_ms', 'burst.first_response_accepted.p95'),
                ('number_confirm_p50_ms', 'burst.number_confirm.p50'), ('number_confirm_p95_ms', 'burst.number_confirm.p95'),
                ('number_confirm_p99_ms', 'burst.number_confirm.p99'), ('issue_complete_s', 'db.issue_complete_s'),
                ('accepted_without_number', 'burst.accepted_without_number'), ('lost_after_2xx', 'db.lost_after_2xx'),
                ('unissued', 'db.store1_unissued'), ('duplicate_numbers', 'db.duplicate_wait_numbers'),
                ('duplicate_member', 'db.duplicate_member_waitings'), ('order_inversions', 'db.order_inversions'),
                ('client_number_mismatch', 'db.client_number_mismatch'), ('rejected_429_first_resp_p95_ms', 'burst.first_response_429.p95'),
                ('issued_while_429', 'db.issued_while_429'), ('storm_end_s', 'db.storm_end_s'), ('max_pending', 'db.max_pending'),
                ('other_store_during_requests', 'other_store.during.requests'), ('other_store_during_errors', 'other_store.during.errors'),
                ('other_store_during_first_p95_ms', 'other_store.during.first_response.p95'),
                ('other_store_before_first_p95_ms', 'other_store.before.first_response.p95')],
    'redis-outage': [(f'{ph}_{k}', f'summary.{ph}.{p}') for ph in ('healthy', 'outage', 'recovery') for k, p in
                     (('requests', 'requests'), ('rate_503', 'rate_503'), ('rate_non200', 'rate_non200'), ('dropped', 'dropped'),
                      ('p50_ms', 'p50'), ('p95_ms', 'p95'), ('p99_ms', 'p99'), ('max_ms', 'max'),
                      ('write_holds', 'write.holds'), ('write_201', 'write.created_201'), ('write_409', 'write.rejected_409'),
                      ('write_fail', 'write.failed_5xx_or_timeout'), ('write_non_failure_ratio', 'write.non_failure_ratio'))]
                    + [(f'{ph}_pg_max_active', f'summary.pg.{ph}.max_active') for ph in ('healthy', 'outage', 'recovery')]
                    + [(f'{ph}_hikari_active_max', f'summary.prom.{ph}.hikari_active_max') for ph in ('healthy', 'outage', 'recovery')]
                    + [(f'{ph}_{m}', f'summary.prom.{ph}.{m}') for ph in ('outage', 'recovery') for m in ('local_hit', 'local_hit_ratio', 'bypass', 'busy', 'compute', 'hit')],
    'notification': [(f'{s}_{k}', f'{s}.{p}') for s in ('connected-10', 'connected-100', 'connected-500', 'churn-100', 'offline-100') for k, p in
                     (('calls', 'calls'), ('call_status', 'call_status'), ('call_http_p95_ms', 'call_http_ms.p95'), ('call_http_p99_ms', 'call_http_ms.p99'),
                      ('loss_ratio', 'loss_ratio'), ('lost', 'lost'), ('lost_while_connected', 'lost_while_connected'),
                      ('recv_p50_ms', 'create_to_receive_ms.p50'), ('recv_p95_ms', 'create_to_receive_ms.p95'), ('recv_p99_ms', 'create_to_receive_ms.p99'),
                      ('notify_results', 'notify_job_results'), ('push_jobs', 'push_jobs'), ('push_results', 'push_job_results'),
                      ('alimtalk_rows', 'alimtalk_rows'), ('outbox_max_age_s', 'outbox_max_age_s'), ('outbox_max_open', 'outbox_max_open'),
                      ('queue_sent', 'queue_sent'))],
}

rows = []
for f in sorted(glob.glob(f'{root}/raw/*/*/summary.json')):
    if 'calibrate' in f: continue
    d = json.load(open(f)); run = os.path.dirname(f)
    variant = os.path.basename(os.path.dirname(run)); name = os.path.basename(run)
    cond, rep = name.rsplit('-r', 1)
    row = {'variant': variant, 'condition': cond, 'rep': rep}
    for col, path in COLS[topic]:
        v = g(d, path); row[col] = json.dumps(v, ensure_ascii=False, sort_keys=True) if isinstance(v, dict) else v
    rows.append(row)
if not rows: sys.exit('결과 없음')
with open(f'{root}/summary-runs.csv', 'w', newline='') as f:
    w = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n'); w.writeheader(); w.writerows(rows)

groups = {}
for r in rows: groups.setdefault((r['variant'], r['condition']), []).append(r)
lines = [f'# {topic} 회차 요약 (자동 생성: tools/hardening-measure/report.py)', '',
         '숫자 열은 "중앙값 (최소~최대, n=회차 수)"이다. 회차별 값은 summary-runs.csv.', '']
for (variant, cond), rs in sorted(groups.items()):
    lines += [f'## {variant} / {cond}', '', '| 지표 | 값 |', '| --- | --- |']
    for col, _ in COLS[topic]:
        vals = [r[col] for r in rs]
        nums = [v for v in vals if isinstance(v, (int, float)) and not isinstance(v, bool)]
        if nums and len(nums) == len(vals):
            med = statistics.median(nums)
            cell = f'{round(med, 4)} ({round(min(nums), 4)}~{round(max(nums), 4)}, n={len(nums)})'
        else:
            cell = ' / '.join('-' if v is None else str(v) for v in vals)
        lines.append(f'| {col} | {cell} |')
    lines.append('')
open(f'{root}/summary.md', 'w').write('\n'.join(lines))
print(f'{len(rows)} runs → {root}/summary-runs.csv, summary.md')
