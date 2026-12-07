"""8회 요약을 표(CSV)로 모은다. 사용: compare.py <results 폴더> <출력 CSV>"""
import csv, json, sys, os
root, dest = sys.argv[1], sys.argv[2]
rows = []
for n in ('1', '3'):
    for fail in ('refuse', 'pause'):
        for jar in ('dev', 'after'):
            p = f'{root}/{n}app-{jar}-{fail}/summary.json'
            if not os.path.exists(p): continue
            d = json.load(open(p)); s = d['summary']; h, o, pg, c = s['healthy'], s['outage'], s['pg'], s['counters']
            spikes = [x for x in d['outage_series'] if x['max'] >= 100]
            rows.append({'apps': n, 'failure': fail, 'jar': jar, 'rate_rps': o['rps'],
                         'outage_requests': o['requests'], 'outage_503': o['status'].get('503', 0), 'outage_503_ratio': o['rate_503'],
                         'outage_other_errors': sum(v for k, v in o['status'].items() if k not in ('200', '503')), 'outage_dropped': o['dropped'],
                         'outage_p50_ms': o['p50'], 'outage_p95_ms': o['p95'], 'outage_p99_ms': o['p99'], 'outage_max_ms': o['max'],
                         'outage_200_p95_ms': o['ok_p95'], 'seconds_with_max_over_100ms': len(spikes),
                         'healthy_p50_ms': h['p50'], 'healthy_p95_ms': h['p95'], 'healthy_p99_ms': h['p99'], 'healthy_503': h['status'].get('503', 0),
                         'pg_outage_max_active': pg['outage_max_active'], 'pg_outage_max_busy': pg['outage_max_busy'],
                         'pg_outage_mean_active': pg['outage_mean_active'], 'pg_healthy_max_active': pg['healthy_max_active'],
                         'local_hit': int(c.get('availability.cache.local.hit', 0)), 'bypass': int(c['availability.cache.bypass']),
                         'busy': int(c['availability.cache.busy']), 'join': int(c['availability.cache.join'])})
with open(dest, 'w', newline='') as f:
    w = csv.DictWriter(f, fieldnames=list(rows[0]), lineterminator='\n'); w.writeheader(); w.writerows(rows)
for r in rows: print(r)
