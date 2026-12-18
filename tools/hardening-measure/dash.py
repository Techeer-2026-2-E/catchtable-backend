"""회차마다 Grafana 패널 PNG를 남긴다. Mac mini의 lab 폴더에서: python3 dash.py <topic> <회차 폴더...>
배포 대시보드(monitoring/dashboards)의 패널을 그대로 복사해 주제별 대시보드 cth-<topic>을 만들고, Y축 범위만 아래 값으로 고정한다.
전후 비교 PNG는 같은 패널·같은 Y축·같은 길이의 시간 범위(회차 시작 기준)다. 값이 축을 넘으면 YMAX를 올리고 전후를 모두 다시 그린다."""
import base64, concurrent.futures, json, os, sys, time, urllib.error, urllib.parse, urllib.request

GRAFANA = 'http://127.0.0.1:13000'
AUTH = 'Basic ' + base64.b64encode(b'admin:cth-local').decode()
# (대시보드 파일, 패널 id, Y축 최대값 또는 None=자동)
PANELS = {
    'waiting': [('custom', 'dispatch-fallback-retry', None), ('backend', 13, None), ('backend', 14, None), ('backend', 15, None), ('backend', 3, None), ('backend', 4, None),
                ('backend', 5, None), ('jvm', 7, 100), ('jvm', 1, None), ('postgresql', 2, None)],
    'redis-outage': [('custom', 'hikari-by-pool', None), ('backend', 4, 100), ('backend', 3, None), ('backend', 10, 100), ('backend', 11, None), ('jvm', 7, 100),
                     ('jvm', 8, None), ('postgresql', 1, None), ('redis', 3, None)],
    'notification': [('backend', 21, None), ('backend', 22, None), ('backend', 23, None), ('backend', 24, None), ('backend', 25, None),
                     ('backend', 2, None), ('jvm', 4, None), ('postgresql', 2, None)],
}
# 회차 시작 시각 기준 (앞, 뒤) 초
WINDOW = {'waiting': (-5, 115), 'redis-outage': (-5, 95), 'notification': (-5, 175)}
# 배포 대시보드에 없는 패널. Hikari 패널은 풀을 합산하므로 R1(조회 풀 분리) 전후를 보려면 풀별로 나눠 본다.
CUSTOM = {
    'hikari-by-pool': ('HikariCP Active Connections by Pool', [
        'sum by (pool) (hikaricp_connections_active{job="catchtable-backend"})',
        'sum by (pool) (hikaricp_connections_pending{job="catchtable-backend"})'], ['active {{pool}}', 'pending {{pool}}']),
    'dispatch-fallback-retry': ('Waiting Dispatch Fallback / Retry', [
        'sum(increase(waiting_dispatch_batch_fallback_total{job="catchtable-backend"}[$__rate_interval]))',
        'sum(increase(waiting_dispatch_retry_total{job="catchtable-backend"}[$__rate_interval]))'], ['fallback', 'retry']),
}
SRC = {'backend': 'backend.json', 'jvm': 'jvm.json', 'postgresql': 'postgresql.json', 'redis': 'redis.json'}


def call(method, path, body=None):
    for attempt in range(8):  # 렌더러가 동시 요청을 429로 거절하면 잠시 뒤 다시 요청한다
        req = urllib.request.Request(GRAFANA + path, method=method, data=json.dumps(body).encode() if body else None,
                                     headers={'Authorization': AUTH, 'Content-Type': 'application/json'})
        try:
            return urllib.request.urlopen(req, timeout=120).read()
        except urllib.error.HTTPError as e:
            if e.code != 429 or attempt == 7: raise
            time.sleep(2 * (attempt + 1))


def build(topic, auto=None):
    panels = []
    for i, (src, pid, ymax) in enumerate(PANELS[topic]):
        if src == 'custom':
            title, exprs, legends = CUSTOM[pid]
            p = {'type': 'timeseries', 'title': title, 'datasource': {'type': 'prometheus', 'uid': 'catchtable-prometheus'},
                 'targets': [{'expr': e, 'legendFormat': l, 'refId': chr(65 + j)} for j, (e, l) in enumerate(zip(exprs, legends))]}
        else:
            d = json.load(open(f'monitoring/dashboards/{SRC[src]}'))
            p = json.loads(json.dumps(next(x for x in d['panels'] if x.get('id') == pid)))
        for job in ('catchtable-backend', 'postgres', 'redis'):  # 회차(run 라벨)만 그린다
            for tg in p.get('targets', []):
                tg['expr'] = tg.get('expr', '').replace(f'job="{job}"', f'job="{job}",run="$run"')
        p['id'] = i + 1; p['gridPos'] = {'x': 0, 'y': i * 8, 'w': 24, 'h': 8}
        p['title'] = f"{p['title']} [{src}#{pid}]"
        dflt = p.setdefault('fieldConfig', {}).setdefault('defaults', {})
        dflt['min'] = 0
        if ymax is None and auto and auto.get(i) is not None: ymax = auto[i]
        if ymax is not None: dflt['max'] = ymax
        panels.append(p)
    dash = {'uid': f'cth-{topic}', 'title': f'cth {topic}', 'panels': panels, 'schemaVersion': 39, 'timezone': 'Asia/Seoul',
            'templating': {'list': [{'name': 'run', 'type': 'textbox', 'query': ''}]}}
    call('POST', '/api/dashboards/db', {'dashboard': dash, 'overwrite': True})
    return panels


def same_axis(topic, runs, panels):
    """비교할 회차 전체에서 패널마다 최대값을 구해 Y축 최대로 쓴다(전후 PNG가 같은 축)."""
    a, b = WINDOW[topic]; out = {}
    for i, p in enumerate(panels):
        top = 0.0
        for run in runs:
            t = start_of(run, topic)
            run_id = next(l.split('=', 1)[1] for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('run_id='))
            for tg in p.get('targets', []):
                expr = tg['expr'].replace('$run', run_id).replace('$__rate_interval', '4s').replace('$__interval', '1s')
                q = urllib.parse.urlencode({'query': expr, 'start': t + a, 'end': t + b, 'step': 1})
                try:
                    res = json.load(urllib.request.urlopen(f'http://127.0.0.1:19090/api/v1/query_range?{q}', timeout=30))['data']['result']
                except Exception:
                    continue
                for series in res:
                    for _, v in series['values']:
                        try:
                            x = float(v)
                        except ValueError:
                            continue
                        if x == x and x != float('inf'): top = max(top, x)
        if top > 0:
            mag = 10 ** (len(str(int(top * 1.1))) - 1)  # 보기 좋은 값으로 올림
            out[i] = (int(top * 1.1 / mag) + 1) * mag if top * 1.1 >= 1 else round(top * 1.1, 3)
    return out


def start_of(run, topic):
    if topic == 'redis-outage': return float(open(f'{run}/k6_start_at').read())
    if topic == 'notification': return float(open(f'{run}/scenes.txt').readline().split()[1])
    meta = dict(l.split('=', 1) for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('load_start='))
    return float(meta['load_start'])


def render(topic, run):
    t = start_of(run, topic); a, b = WINDOW[topic]
    run_id = next(l.split('=', 1)[1] for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('run_id='))
    os.makedirs(f'{run}/panels', exist_ok=True)

    def one(i, src, pid):
        q = urllib.parse.urlencode({'orgId': 1, 'panelId': i + 1, 'from': int((t + a) * 1000), 'to': int((t + b) * 1000),
                                    'width': 1000, 'height': 360, 'tz': 'Asia/Seoul', 'var-run': run_id})
        png = call('GET', f'/render/d-solo/cth-{topic}/x?{q}')
        open(f'{run}/panels/{i + 1:02d}-{src}-{pid}.png', 'wb').write(png)

    with concurrent.futures.ThreadPoolExecutor(2) as ex:  # 렌더러가 패널 여러 개를 함께 그린다
        list(ex.map(lambda x: one(*x), [(i, src, pid) for i, (src, pid, _) in enumerate(PANELS[topic])]))


if __name__ == '__main__':
    topic = sys.argv[1]
    panels = build(topic)
    redo = os.environ.get('REDO') == '1'
    if os.environ.get('SAME_AXIS') == '1':  # 넘긴 회차 전체를 같은 Y축으로 다시 그린다
        axis = same_axis(topic, [r.rstrip('/') for r in sys.argv[2:]], panels)
        build(topic, axis); redo = True
        print('axis', {f'{i + 1:02d}': v for i, v in axis.items()}, flush=True)  # 기본은 패널이 다 있는 회차를 건너뛴다(Y축을 바꿨으면 REDO=1)
    for run in sys.argv[2:]:
        run = run.rstrip('/')
        if not redo and len([f for f in os.listdir(f'{run}/panels') if f.endswith('.png')] if os.path.isdir(f'{run}/panels') else []) == len(PANELS[topic]):
            continue
        render(topic, run)
        print('rendered', run, flush=True)
