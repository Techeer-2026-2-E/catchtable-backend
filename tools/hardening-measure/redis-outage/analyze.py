"""Redis 장애 1회 요약(k6 CSV, PG 표본, Prometheus). 사용: analyze.py <회차 폴더> [--calibrate] → summary.json"""
import csv, gzip, json, sys, collections, statistics, urllib.parse, urllib.request

out = sys.argv[1]
calibrate = '--calibrate' in sys.argv
PROM = 'http://127.0.0.1:19090/api/v1/query'


def pct(xs, p):
    if not xs: return None
    xs = sorted(xs); k = (len(xs) - 1) * p / 100; f = int(k); c = min(f + 1, len(xs) - 1)
    return round(xs[f] + (xs[c] - xs[f]) * (k - f), 1)


dur = collections.defaultdict(list); status = collections.defaultdict(collections.Counter)
dropped = collections.Counter(); by_sec = collections.defaultdict(list)
with gzip.open(f'{out}/k6.csv.gz', 'rt') as f:
    for r in csv.DictReader(f):
        ph = (r.get('scenario') or '').replace('w_', '')
        name = r.get('name') or ''
        if r['metric_name'] == 'http_req_duration':
            key = (ph, 'read' if name == 'availability' else name)
            v = float(r['metric_value']); dur[key].append(v); status[key][r.get('status') or '0'] += 1
            if key[1] == 'read': by_sec[int(r['timestamp'])].append((v, r.get('status')))
        elif r['metric_name'] == 'dropped_iterations':
            dropped[(ph, 'write' if r.get('scenario', '').startswith('w_') else 'read')] += int(float(r['metric_value']))

secs = {'warm': 10, 'healthy': 15, 'outage': 30, 'recovery': 30}
summary = {}
for ph in secs:
    k = (ph, 'read')
    if k not in dur: continue
    n = len(dur[k]); st = status[k]
    summary[ph] = {'requests': n, 'rps': round(n / secs[ph], 1), 'status': dict(st), 'dropped': dropped[k],
                   'rate_503': round(st['503'] / n, 4), 'rate_non200': round((n - st['200']) / n, 4),
                   'p50': pct(dur[k], 50), 'p95': pct(dur[k], 95), 'p99': pct(dur[k], 99), 'max': round(max(dur[k]), 1)}
    h = status.get((ph, 'hold'))
    if h:
        total = sum(h.values()); fail = sum(v for s, v in h.items() if s in ('0',) or s.startswith('5'))
        summary[ph]['write'] = {'holds': total, 'status': dict(h), 'created_201': h['201'], 'rejected_409': h['409'],
                                'failed_5xx_or_timeout': fail, 'success_ratio': round(h['201'] / total, 4),
                                'non_failure_ratio': round(1 - fail / total, 4), 'p95': pct(dur[(ph, 'hold')], 95),
                                'dropped': dropped[(ph, 'write')]}

if calibrate:
    json.dump(summary, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1); print(json.dumps(summary)); sys.exit()

t_k6 = float(open(f'{out}/k6_start_at').read()); fail_at = float(open(f'{out}/fail_at').read())
restore_at = float(open(f'{out}/restore_at').read())
windows = {'healthy': (t_k6 + 10, t_k6 + 25), 'outage': (fail_at, restore_at), 'recovery': (restore_at, restore_at + 30)}

series = []  # 장애·복구 1초 단위(장애 시작 기준 초)
for t in sorted(by_sec):
    if t < int(fail_at) or t > int(restore_at) + 30: continue
    vs = [v for v, _ in by_sec[t]]
    series.append({'sec': t - int(fail_at), 'n': len(vs), 'n503': sum(1 for _, s in by_sec[t] if s == '503'),
                   'p95': pct(vs, 95), 'max': round(max(vs), 1)})

pg = [tuple(float(x) for x in l.strip().split('|')) for l in open(f'{out}/pg.txt') if l.count('|') == 3]
summary['pg'] = {}
for ph, (a, b) in windows.items():
    xs = [p for p in pg if a <= p[0] < b]
    summary['pg'][ph] = {'samples': len(xs), 'max_active': max((int(p[1]) for p in xs), default=None),
                         'mean_active': round(statistics.mean(p[1] for p in xs), 2) if xs else None,
                         'max_busy': max((int(p[2]) for p in xs), default=None), 'max_conn': max((int(p[3]) for p in xs), default=None)}


def prom(q, at):
    try:
        u = PROM + '?' + urllib.parse.urlencode({'query': q, 'time': at})
        res = json.load(urllib.request.urlopen(u, timeout=5))['data']['result']
        return round(float(res[0]['value'][1]), 2) if res else 0.0
    except Exception as e:
        return f'error: {e}'


def prom_by(q, at):  # 풀(pool 라벨)마다 값
    try:
        u = PROM + '?' + urllib.parse.urlencode({'query': q, 'time': at})
        return {x['metric'].get('pool', '-'): round(float(x['value'][1]), 2) for x in json.load(urllib.request.urlopen(u, timeout=5))['data']['result']}
    except Exception as e:
        return f'error: {e}'


run_id = next((l.split('=', 1)[1] for l in open(f'{out}/meta.txt').read().split('\n') if l.startswith('run_id=')), '')
summary['prom'] = {}
for ph, (a, b) in windows.items():
    w = f'{max(1, int(b - a))}s'
    c = lambda m: prom(f'sum(increase({m}{{job="catchtable-backend"}}[{w}]))', b)
    m = {k: c(f'availability_cache_{k}_total') for k in ('hit', 'compute', 'bypass', 'busy', 'join', 'local_hit')}
    m['hikari_active_max'] = prom(f'max_over_time(sum(hikaricp_connections_active{{job="catchtable-backend"}})[{w}:1s])', b)
    m['hikari_active_max_by_pool'] = prom_by(f'max_over_time((sum by (pool) (hikaricp_connections_active{{job="catchtable-backend",run="{run_id}"}}))[{w}:1s])', b)
    m['hikari_pending_max'] = prom(f'max_over_time(sum(hikaricp_connections_pending{{job="catchtable-backend"}})[{w}:1s])', b)
    reqs = summary.get(ph, {}).get('requests')
    if reqs and isinstance(m['local_hit'], float): m['local_hit_ratio'] = round(m['local_hit'] / reqs, 4)
    summary['prom'][ph] = m

counters = collections.defaultdict(float)
for line in open(f'{out}/counters.txt'):
    parts = line.split()
    if len(parts) == 3: counters[parts[1]] += float(parts[2])
summary['counters_total'] = dict(counters)
summary['windows'] = windows
json.dump({'summary': summary, 'series': series}, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1)
o, rcv = summary.get('outage', {}), summary.get('recovery', {})
print(json.dumps({'outage_503': o.get('rate_503'), 'outage_p95': o.get('p95'), 'outage_p99': o.get('p99'),
                  'outage_write_ok': o.get('write', {}).get('non_failure_ratio'), 'recovery_503': rcv.get('rate_503'),
                  'recovery_p99': rcv.get('p99'), 'pg_outage_max_active': summary['pg']['outage']['max_active'],
                  'local_hit_outage': summary['prom']['outage'].get('local_hit')}))
