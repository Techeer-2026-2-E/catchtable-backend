"""웨이팅 1회 결과 요약. 사용: analyze.py <회차 폴더>  →  summary.json
클라이언트 시각은 폭주 시작(0ms) 기준, DB 시각은 epoch 초다. 분위수는 선형 보간."""
import csv, json, sys, collections

out = sys.argv[1]


def pct(xs, p):
    if not xs:
        return None
    xs = sorted(xs); k = (len(xs) - 1) * p / 100; f = int(k); c = min(f + 1, len(xs) - 1)
    return round(xs[f] + (xs[c] - xs[f]) * (k - f), 1)


def dist(xs):
    return {'n': len(xs), 'p50': pct(xs, 50), 'p95': pct(xs, 95), 'p99': pct(xs, 99), 'max': round(max(xs), 1) if xs else None}


meta = dict(l.split('=', 1) for l in open(f'{out}/meta.txt').read().split('\n') if '=' in l and not l.startswith('switch_env'))
window_ms = float(meta['window'].rstrip('s')) * 1000 if 'window' in meta else None
recs = [json.loads(l) for l in open(f'{out}/client.jsonl') if l.strip()]
burst = [r for r in recs if r.get('k') == 'w' and r['store'] == 1]
other = [r for r in recs if r.get('k') == 'w' and r['store'] == 2]

status = collections.Counter(str(r['status']) if not r.get('err') else 'error' for r in burst)
accepted = [r for r in burst if r['status'] in (200, 201, 202)]
first = [r['resp'] - r['send'] for r in burst if not r.get('err')]
first_ok = [r['resp'] - r['send'] for r in accepted]
first_429 = [r['resp'] - r['send'] for r in burst if r['status'] == 429]
number = [r['number'] - r['send'] for r in accepted if r.get('number')]
event = [r['eventAt'] - r['send'] for r in accepted if r.get('eventAt')]  # W1: 번호 발급 SSE 이벤트 수신까지
number_sse = [r['number'] - r['send'] for r in accepted if r.get('number') and r.get('sse')]  # 구독 고객(이벤트 뒤 재조회 또는 재조회)
number_poll = [r['number'] - r['send'] for r in accepted if r.get('number') and not r.get('sse')]  # 재조회만 하는 고객
no_number = [r for r in accepted if not r.get('number')]
lag = [r['send'] - r['sched'] for r in burst]
sent_in_window = sum(1 for r in burst if window_ms is None or r['send'] <= window_ms) if burst else 0

# DB 대조
rows = list(csv.DictReader(open(f'{out}/receipts.csv')))
db1 = [r for r in rows if r['store_id'] == '1']
by_receipt = {r['receipt_id']: r for r in rows}
lost = [r for r in accepted if r.get('receipt') and r['receipt'] not in by_receipt]  # 2xx 응답을 받았는데 장부에 없는 표
unissued = [r for r in db1 if not r['wait_number']]
numbers = [int(r['wait_number']) for r in db1 if r['wait_number']]
dup_numbers = sum(c - 1 for c in collections.Counter(numbers).values() if c > 1)
waits = list(csv.DictReader(open(f'{out}/waiting.csv')))
w1 = [w for w in waits if w['store_id'] == '1']
dup_members = sum(c - 1 for c in collections.Counter(w['member_id'] for w in w1).values() if c > 1)
issued = [r for r in db1 if r['wait_number']]  # intake_sequence 순으로 정렬돼 있다
inversions = sum(1 for a, b in zip(issued, issued[1:]) if int(b['wait_number']) < int(a['wait_number']))
client_mismatch = sum(1 for r in accepted if r.get('waitNumber') and r.get('receipt') in by_receipt
                      and by_receipt[r['receipt']]['wait_number'] and int(by_receipt[r['receipt']]['wait_number']) != r['waitNumber'])
acc_at = [float(r['accepted_epoch']) for r in db1 if r.get('accepted_epoch')]
issued_at = sorted(float(r['issued_epoch']) for r in db1 if r.get('issued_epoch'))
issue_complete_s = round(issued_at[-1] - min(acc_at), 2) if issued_at and acc_at else None

# 초당 발급 수(DB) — 429가 나가는 동안에도 발급이 이어지는지 본다
issue_gaps_5s = sum(1 for a, b in zip(issued_at, issued_at[1:]) if b - a >= 5)  # 발급이 5초 넘게 멈춘 횟수
per_sec = collections.Counter(int(t - min(acc_at)) for t in issued_at) if acc_at else {}
r429 = [r for r in burst if r['status'] == 429]
storm_end_s = max((r['resp'] for r in r429), default=0) / 1000
issued_during_storm = sum(1 for t in issued_at if acc_at and t - min(acc_at) <= storm_end_s) if r429 else None

# 다른 매장: 폭주 구간(0 ~ 창+5초)과 그 앞(-3~0초)
def other_stats(sel):
    xs = [r for r in other if sel(r['sched'])]
    errs = sum(1 for r in xs if r.get('err') or r['status'] not in (200, 201, 202))
    return {'requests': len(xs), 'errors': errs, 'status': dict(collections.Counter(str(r['status']) for r in xs)),
            'first_response': dist([r['resp'] - r['send'] for r in xs if not r.get('err')]),
            'number_confirm': dist([r['number'] - r['send'] for r in xs if r.get('number')]),
            'no_number': sum(1 for r in xs if r['status'] in (200, 201, 202) and not r.get('number'))}

pg = [l.strip().split('|') for l in open(f'{out}/pg.txt') if l.count('|') == 3]


def max_heap():  # 회차(run 라벨) 동안 앱 힙 사용량 합의 최대값(바이트, Prometheus)
    import urllib.parse, urllib.request
    run_id = meta.get('run_id')
    q = f'max_over_time(sum(jvm_memory_used_bytes{{job="catchtable-backend",area="heap",run="{run_id}"}})[15m:1s])'
    try:
        r = json.load(urllib.request.urlopen('http://127.0.0.1:19090/api/v1/query?' + urllib.parse.urlencode({'query': q}), timeout=5))['data']['result']
        return int(float(r[0]['value'][1])) if r else None
    except Exception:
        return None
# W1 확인용: 알림 작업(DB), 알림 지표(Prometheus), 부하 생성기의 구독 연결 상태
def notify_info():
    import os, urllib.parse, urllib.request
    info = {}
    if os.path.exists(f'{out}/notify-jobs.csv'):
        jobs = list(csv.DictReader(open(f'{out}/notify-jobs.csv')))
        info['jobs'] = {f"{j['kind']}:{j['event_type']}:{j['status']}:{j['result']}": int(j['n']) for j in jobs}
        reg = [j for j in jobs if j['kind'] == 'NOTIFY' and j['event_type'] == 'WAITING_REGISTERED']
        info['registered_total'] = sum(int(j['n']) for j in reg)
        info['registered_by_result'] = {(j['result'] or j['status']): int(j['n']) for j in reg}
        info['open_at_end'] = sum(int(j['n']) for j in jobs if j['status'] in ('PENDING', 'PROCESSING'))
        info['no_connection_retried'] = sum(int(j.get('retried') or 0) for j in jobs if j['result'] == 'NO_CONNECTION')
    run_id, a = meta.get('run_id'), int(meta.get('load_start', 0)) - 5
    b = int(meta.get('notify_drain_end') or meta.get('load_end') or a + 120)
    sel = f'job="catchtable-backend",run="{run_id}"'

    def prom(q):
        try:
            r = json.load(urllib.request.urlopen('http://127.0.0.1:19090/api/v1/query?' + urllib.parse.urlencode({'query': q, 'time': b}), timeout=5))['data']['result']
            return {','.join(f'{k}={v}' for k, v in sorted(x['metric'].items())) or 'all': round(float(x['value'][1]), 2) for x in r}
        except Exception as e:
            return f'error: {e}'
    w = f'{max(1, b - a)}s'
    info['prom_results_increase'] = prom(f'sum by (lane, result) (increase(notification_job_results_total{{{sel}}}[{w}]))')
    info['prom_open_max'] = prom(f'max by (lane, status) (max_over_time(notification_job_open{{{sel}}}[{w}]))')
    info['prom_oldest_age_max'] = prom(f'max by (lane) (max_over_time(notification_job_oldest_age_seconds{{{sel}}}[{w}]))')
    subs = [r for r in burst if r.get('sse')]
    t0 = next((r['epoch'] for r in recs if r.get('k') == 't0'), None)
    delays = []  # 번호 발급(DB waiting 생성)부터 이벤트 도착까지(같은 Docker VM 시계)
    for r in subs:
        row = by_receipt.get(r.get('receipt') or '')
        if t0 and r.get('eventAnyAt') and row and row.get('issued_epoch'):
            delays.append((t0 + r['eventAnyAt'] / 1000 - float(row['issued_epoch'])) * 1000)
    info['event_any'] = sum(1 for r in subs if r.get('eventAnyAt'))
    info['event_before_poll'] = sum(1 for r in subs if r.get('eventAt'))
    info['subscribers_accepted'] = sum(1 for r in subs if r['status'] in (200, 201, 202))
    info['issue_to_event_ms'] = dist(delays)
    acc = info['subscribers_accepted']
    info['event_before_poll_ratio'] = round(info['event_before_poll'] / acc, 4) if acc else None
    info['event_any_ratio'] = round(info['event_any'] / acc, 4) if acc else None
    # 발급 시각(첫 접수 기준 5초 칸)별 구독자 수신 비율(늦게라도)
    first = min((float(x['accepted_epoch']) for x in rows if x['store_id'] == '1' and x.get('accepted_epoch')), default=None)
    buckets = collections.defaultdict(lambda: [0, 0])
    for r in subs:
        row = by_receipt.get(r.get('receipt') or '')
        if first and row and row.get('issued_epoch'):
            cell = buckets[int((float(row['issued_epoch']) - first) // 5) * 5]; cell[0] += 1; cell[1] += 1 if r.get('eventAnyAt') else 0
    info['event_any_by_issue_5s'] = {k: f'{v[1]}/{v[0]}' for k, v in sorted(buckets.items())}
    info['notify_drain_s'] = (int(meta['notify_drain_end']) - int(meta['load_start'])) if meta.get('notify_drain_end') else None
    info['prom_lane_wait_timeout'] = prom(f'sum(increase(waiting_dispatch_lane_wait_timeout_total{{{sel}}}[{w}]))')
    info['client'] = {'subscribers': len(subs), 'connected': sum(1 for r in subs if r.get('sseConnect')),
                      'connect_failures': sum(r.get('sseFail', 0) for r in subs), 'closed_before_number': sum(r.get('sseClosed', 0) for r in subs),
                      'with_events': sum(1 for r in subs if r.get('sseEvents')), 'got_number_event': sum(1 for r in subs if r.get('eventAt'))}
    return info


summary = {
    'meta': meta,
    'burst': {'requests': len(burst), 'status': dict(status), 'sent_within_window': sent_in_window,
              'generator_lag_ms': dist(lag),
              'first_response_all': dist(first), 'first_response_accepted': dist(first_ok), 'first_response_429': dist(first_429),
              'number_confirm': dist(number), 'number_event': dist(event),
              'sse_subscribers': sum(1 for r in burst if r.get('sse')),
              'number_confirm_sse': dist(number_sse), 'number_confirm_poll': dist(number_poll), 'accepted_without_number': len(no_number),
              'polls': dist([r['polls'] for r in accepted]), 'poll_errors': sum(r['pollErrors'] for r in accepted),
              'retry_after_429': dict(collections.Counter(r.get('retryAfter') for r in r429)),
              'retry_after_202': dict(collections.Counter(r.get('retryAfter') for r in accepted if r['status'] == 202))},
    'db': {'store1_receipts': len(db1), 'store1_issued': len(issued), 'store1_unissued': len(unissued),
           'lost_after_2xx': len(lost), 'duplicate_wait_numbers': dup_numbers, 'duplicate_member_waitings': dup_members,
           'order_inversions': inversions, 'client_number_mismatch': client_mismatch,
           'issue_complete_s': issue_complete_s, 'issue_gaps_5s': issue_gaps_5s, 'issued_per_second': dict(sorted(per_sec.items())),
           'issued_while_429': issued_during_storm, 'storm_end_s': round(storm_end_s, 2) if r429 else None,
           'max_heap_used_mb': (lambda b: round(b / 1048576) if b else None)(max_heap()), 'max_pending': max((int(p[1]) for p in pg), default=None), 'max_active_db_conn': max((int(p[3]) for p in pg), default=None)},
    'notify': notify_info(),
    'other_store': {'before': other_stats(lambda s: s < 0),
                    'during': other_stats(lambda s: 0 <= s <= (window_ms or 1000) + 5000),
                    'after': other_stats(lambda s: s > (window_ms or 1000) + 5000)},
}
json.dump(summary, open(f'{out}/summary.json', 'w'), ensure_ascii=False, indent=1)
b, d = summary['burst'], summary['db']
print(json.dumps({'status': b['status'], 'first_p95': b['first_response_accepted']['p95'], 'number_p95': b['number_confirm']['p95'],
                  'number_p99': b['number_confirm']['p99'], 'issue_s': d['issue_complete_s'], 'lost': d['lost_after_2xx'],
                  'unissued': d['store1_unissued'], 'dup': d['duplicate_wait_numbers'], 'inv': d['order_inversions'],
                  'other_err': summary['other_store']['during']['errors']}, ensure_ascii=False))
