"""k6 CSV와 PG 표본을 구간별로 요약한다. 사용: analyze.py <결과 폴더> [--calibrate]"""
import csv, gzip, json, sys, collections, statistics

out = sys.argv[1]
calibrate = '--calibrate' in sys.argv

def pct(xs, p):
    if not xs: return None
    xs = sorted(xs); k = (len(xs) - 1) * p / 100; f = int(k); c = min(f + 1, len(xs) - 1)
    return round(xs[f] + (xs[c] - xs[f]) * (k - f), 1)

dur = collections.defaultdict(list); ok = collections.defaultdict(list)
status = collections.defaultdict(collections.Counter); dropped = collections.Counter()
per_sec = collections.defaultdict(list); first = {}
with gzip.open(f'{out}/k6.csv.gz', 'rt') as f:
    for r in csv.DictReader(f):
        ph = r.get('scenario') or ''
        if r['metric_name'] == 'http_req_duration':
            v = float(r['metric_value']); t = int(r['timestamp'])
            dur[ph].append(v); status[ph][r.get('status') or '0'] += 1
            if r.get('status') == '200': ok[ph].append(v)
            first.setdefault(ph, t); per_sec[ph].append((t, v, r.get('status')))
        elif r['metric_name'] == 'dropped_iterations':
            dropped[ph] += int(float(r['metric_value']))

summary = {}
for ph in ('warm', 'healthy', 'outage'):
    if ph not in dur: continue
    n = len(dur[ph]); secs = {'warm': 10, 'healthy': 15, 'outage': 30}[ph]
    summary[ph] = {'requests': n, 'rps': round(n / secs, 1), 'status': dict(status[ph]), 'dropped': dropped[ph],
                   'rate_503': round(status[ph]['503'] / n, 4) if n else None,
                   'p50': pct(dur[ph], 50), 'p95': pct(dur[ph], 95), 'p99': pct(dur[ph], 99),
                   'ok_p50': pct(ok[ph], 50), 'ok_p95': pct(ok[ph], 95), 'ok_p99': pct(ok[ph], 99), 'max': round(max(dur[ph]), 1)}

if calibrate:
    print(json.dumps(summary, ensure_ascii=False)); json.dump(summary, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1); sys.exit()

# 장애 구간 1초 단위: 요청 수, 503 수, p95, 최대
series = []
buckets = collections.defaultdict(list)
for t, v, s in per_sec.get('outage', []): buckets[t].append((v, s))
for t in sorted(buckets):
    vs = [v for v, _ in buckets[t]]
    series.append({'sec': t - first['outage'], 'n': len(vs), 'n503': sum(1 for _, s in buckets[t] if s == '503'),
                   'p95': pct(vs, 95), 'max': round(max(vs), 1)})

pg = []
for line in open(f'{out}/pg.txt'):
    parts = line.strip().split('|')
    if len(parts) == 4: pg.append((float(parts[0]), int(parts[1]), int(parts[2]), int(parts[3])))
fail_at = float(open(f'{out}/fail_at').read())  # 자정을 넘겨도 맞도록 절대 시각(epoch 초)으로 비교
before = [p for p in pg if p[0] < fail_at]; after = [p for p in pg if p[0] >= fail_at]
summary['pg'] = {'samples': len(pg),
                 'healthy_max_active': max((p[1] for p in before), default=None), 'healthy_max_busy': max((p[2] for p in before), default=None),
                 'outage_max_active': max((p[1] for p in after), default=None), 'outage_max_busy': max((p[2] for p in after), default=None),
                 'outage_mean_active': round(statistics.mean(p[1] for p in after), 2) if after else None,
                 'max_connections': max((p[3] for p in pg), default=None)}
counters = collections.defaultdict(float)
for line in open(f'{out}/counters.txt'):
    _, m, v = line.split(); counters[m] += float(v)
summary['counters'] = dict(counters)
summary['meta'] = open(f'{out}/meta').read().strip()
json.dump({'summary': summary, 'outage_series': series}, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1)
print(json.dumps(summary, ensure_ascii=False))
