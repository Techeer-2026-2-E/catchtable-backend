"""알림 1회(다섯 장면) 요약. 사용: analyze.py <회차 폴더> → summary.json
유실 = 2xx 호출 중 해당 고객이 호출 이후 WAITING_CALLED 이벤트를 받지 못한 건(마지막 호출 뒤 10초까지 기다림).
지연(생성→수신) = 점주 호출 요청을 보낸 시각부터 고객이 WAITING_CALLED를 받은 시각까지(같은 프로세스 시계)."""
import csv, json, sys, collections

out = sys.argv[1]


def pct(xs, p):
    if not xs: return None
    xs = sorted(xs); k = (len(xs) - 1) * p / 100; f = int(k); c = min(f + 1, len(xs) - 1)
    return round(xs[f] + (xs[c] - xs[f]) * (k - f), 1)


def dist(xs):
    return {'n': len(xs), 'p50': pct(xs, 50), 'p95': pct(xs, 95), 'p99': pct(xs, 99), 'max': round(max(xs), 1) if xs else None}


scenes = {}
marks = [l.split() for l in open(f'{out}/scenes.txt')]
for name, t in marks:
    if name.endswith('-end'): scenes[name[:-4]]['end'] = float(t)
    else: scenes[name] = {'start': float(t)}
jobs = list(csv.DictReader(open(f'{out}/jobs.csv')))
alim = list(csv.DictReader(open(f'{out}/alimtalk.csv')))
pg = [tuple(float(x) for x in l.strip().split('|')) for l in open(f'{out}/pg.txt') if l.count('|') == 3]
store_of = {'connected-10': 1, 'connected-100': 2, 'connected-500': 3, 'churn-100': 4, 'offline-100': 5}

summary = {'meta': open(f'{out}/meta.txt').read()}
for name, w in scenes.items():
    store = store_of[name]
    recs = [json.loads(l) for l in open(f'{out}/{name}.jsonl') if l.strip()]
    calls = [r for r in recs if r['k'] == 'call']
    evs = [r for r in recs if r['k'] == 'ev']
    called = collections.defaultdict(list)
    for e in evs:
        if e['name'] == 'WAITING_CALLED': called[e['member']].append(e['at'])
    opens = collections.defaultdict(list)  # 회원별 (열린 시각, 닫힌 시각)
    for r in recs:
        if r['k'] == 'ev' and r['name'] == 'connect': opens[(r['member'], r['conn'])].append(r['at'])
        if r['k'] == 'close': opens[(r['member'], r['conn'])].append(r['at'])
    ok = [c for c in calls if 200 <= c['status'] < 300]
    lat, lost, lost_conn = [], 0, 0
    for c in ok:
        got = [t for t in called[c['member']] if t >= c['send']]
        if got: lat.append(min(got) - c['send'])
        else:
            lost += 1
            # 호출 순간 연결이 열려 있었는지(connect 수신 ~ close 사이)
            if any(len(v) == 2 and v[0] <= c['send'] <= v[1] for (m, _), v in opens.items() if m == c['member']): lost_conn += 1
    members = {c['member'] for c in calls}
    nj = [j for j in jobs if j['kind'] == 'NOTIFY' and j['event_type'] == 'WAITING_CALLED' and j['member_id'] and int(j['member_id']) in members]
    pj = [j for j in jobs if j['kind'] == 'PUSH' and j['member_id'] and int(j['member_id']) in members]
    qj = [j for j in jobs if j['kind'] in ('QUEUE', 'REFRESH') and j['store_id'] == str(store)]
    done_lat = [(float(j['finished_epoch']) - float(j['created_epoch'])) * 1000 for j in nj if j['finished_epoch']]
    ps = [p for p in pg if w['start'] <= p[0] <= w.get('end', 1e18) + 3]
    am = [a for a in alim if int(a['member_id']) in members]
    conn_status = collections.Counter(r.get('status') or r.get('err', '')[:40] for r in recs if r['k'] == 'close' and r.get('err'))
    summary[name] = {
        'calls': len(calls), 'call_status': dict(collections.Counter(str(c['status']) for c in calls)),
        'call_http_ms': dist([c['resp'] - c['send'] for c in calls if not c.get('err')]),
        'delivered': len(lat), 'lost': lost, 'loss_ratio': round(lost / len(ok), 4) if ok else None,
        'lost_while_connected': lost_conn,
        'create_to_receive_ms': dist(lat),
        'acks': dict(collections.Counter(str(r['status']) for r in recs if r['k'] == 'ack')),
        'sse_connects': sum(1 for e in evs if e['name'] == 'connect'), 'sse_connect_failures': dict(conn_status),
        'position_events': sum(1 for e in evs if e['name'] == 'WAITING_POSITION_CHANGED'),
        'notify_job_results': dict(collections.Counter(j['result'] or j['status'] for j in nj)),
        'notify_job_create_to_done_ms': dist(done_lat),
        'push_jobs': len(pj), 'push_job_results': dict(collections.Counter(j['result'] or j['status'] for j in pj)),
        'alimtalk_rows': len(am), 'alimtalk_status': dict(collections.Counter(a['status'] for a in am)),
        # 알림톡으로 실제 넘어간 건(N3는 확인된 호출을 SKIPPED로 남긴다)과 호출 대비 비율
        'alimtalk_handed': sum(1 for a in am if a['status'] != 'SKIPPED'),
        'alimtalk_ratio': round(sum(1 for a in am if a['status'] != 'SKIPPED') / len(ok), 4) if ok else None,
        'queue_refresh_jobs': dict(collections.Counter(f"{j['kind']}:{j['result'] or j['status']}" for j in qj)),
        'queue_sent': sum(int(j['sent_count'] or 0) for j in qj if j['kind'] == 'QUEUE'),
        'queue_recipients': sum(int(j['recipients'] or 0) for j in qj if j['kind'] == 'QUEUE'),
        'outbox_max_age_s': round(max((p[1] for p in ps), default=0), 3), 'outbox_max_open': int(max((p[2] for p in ps), default=0)),
        'max_active_db_conn': int(max((p[3] for p in ps), default=0)),
    }
json.dump(summary, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1)
for k, v in summary.items():
    if k == 'meta': continue
    print(k, json.dumps({x: v[x] for x in ('call_status', 'loss_ratio', 'lost_while_connected', 'notify_job_results', 'push_job_results', 'alimtalk_rows', 'outbox_max_age_s')}, ensure_ascii=False),
          'http_p95', v['call_http_ms']['p95'], 'recv_p95', v['create_to_receive_ms']['p95'])
