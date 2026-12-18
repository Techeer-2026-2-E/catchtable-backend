"""회차마다 Grafana 패널 PNG를 남긴다. Mac mini의 lab 폴더에서: python3 dash.py <topic> <회차 폴더...>
배포 대시보드(monitoring/dashboards)의 패널을 그대로 복사해 주제별 대시보드 cth-<topic>을 만들고, Y축 범위만 아래 값으로 고정한다.
전후 비교 PNG는 같은 패널·같은 Y축·같은 길이의 시간 범위(회차 시작 기준)다. 값이 축을 넘으면 YMAX를 올리고 전후를 모두 다시 그린다."""
import base64, json, os, sys, urllib.parse, urllib.request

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
    req = urllib.request.Request(GRAFANA + path, method=method, data=json.dumps(body).encode() if body else None,
                                 headers={'Authorization': AUTH, 'Content-Type': 'application/json'})
    return urllib.request.urlopen(req, timeout=120).read()


def build(topic):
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
        if ymax is not None: dflt['max'] = ymax
        panels.append(p)
    dash = {'uid': f'cth-{topic}', 'title': f'cth {topic}', 'panels': panels, 'schemaVersion': 39, 'timezone': 'Asia/Seoul',
            'templating': {'list': [{'name': 'run', 'type': 'textbox', 'query': ''}]}}
    call('POST', '/api/dashboards/db', {'dashboard': dash, 'overwrite': True})


def start_of(run, topic):
    if topic == 'redis-outage': return float(open(f'{run}/k6_start_at').read())
    if topic == 'notification': return float(open(f'{run}/scenes.txt').readline().split()[1])
    meta = dict(l.split('=', 1) for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('load_start='))
    return float(meta['load_start'])


def render(topic, run):
    t = start_of(run, topic); a, b = WINDOW[topic]
    run_id = next(l.split('=', 1)[1] for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('run_id='))
    os.makedirs(f'{run}/panels', exist_ok=True)
    for i, (src, pid, _) in enumerate(PANELS[topic]):
        q = urllib.parse.urlencode({'orgId': 1, 'panelId': i + 1, 'from': int((t + a) * 1000), 'to': int((t + b) * 1000),
                                    'width': 1000, 'height': 360, 'tz': 'Asia/Seoul', 'var-run': run_id})
        png = call('GET', f'/render/d-solo/cth-{topic}/x?{q}')
        open(f'{run}/panels/{i + 1:02d}-{src}-{pid}.png', 'wb').write(png)


if __name__ == '__main__':
    topic = sys.argv[1]
    build(topic)
    for run in sys.argv[2:]:
        render(topic, run.rstrip('/'))
        print('rendered', run)
