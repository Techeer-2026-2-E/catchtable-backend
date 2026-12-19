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
# 발표용(SLIDE=1): 밝은 테마, 한글 제목과 범례, panels-slide/에 저장. 이름에 가운데 점을 쓰지 않는다.
SLIDE = os.environ.get('SLIDE') == '1'
SLIDE_TITLE = {
    ('backend', 2): 'API 요청 수 (초당)', ('backend', 3): 'API 응답 시간 p95, p99', ('backend', 4): '서버 오류 비율 (5xx)',
    ('backend', 5): '클라이언트 오류 비율 (4xx, 409)', ('backend', 10): '예약 가능 조회 캐시 적중률',
    ('backend', 11): '캐시 우회, 혼잡 거절, 로컬 응답 (초당)', ('backend', 13): '접수 대기 건수', ('backend', 14): '묶음당 접수 건수',
    ('backend', 15): '발급 대체 경로와 Redis 사용 불가 (초당)', ('backend', 21): '가장 오래된 미처리 알림 작업 나이',
    ('backend', 22): '미처리 알림 작업 수', ('backend', 23): '알림 전달 결과', ('backend', 24): '알림 생성부터 전송까지 p95, p99',
    ('backend', 25): 'SSE 연결 수립 (초당)', ('jvm', 1): 'JVM CPU 사용률', ('jvm', 4): 'Tomcat 연결 수', ('jvm', 7): 'HikariCP 풀 사용률',
    ('jvm', 8): 'HikariCP 대기 스레드와 평균 획득 시간', ('postgresql', 1): 'PostgreSQL 연결 수', ('postgresql', 2): 'PostgreSQL 초당 트랜잭션',
    ('redis', 3): 'Redis 연결 클라이언트 수', ('custom', 'hikari-by-pool'): '풀별 HikariCP 사용 중 연결과 대기',
    ('custom', 'dispatch-fallback-retry'): '번호 발급 대체 경로와 재시도',
}
SLIDE_LEGEND = {
    ('backend', 11): ['우회 (DB 직접 계산)', '혼잡 거절', '로컬 응답'], ('backend', 15): ['대체 경로', 'Redis 사용 불가'],
    ('backend', 21): ['{{lane}} 레인'], ('backend', 22): ['{{lane}} {{status}}'],
    ('custom', 'hikari-by-pool'): ['사용 중 {{pool}}', '대기 {{pool}}'], ('custom', 'dispatch-fallback-retry'): ['대체 경로', '재시도'],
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
        if SLIDE:
            p['title'] = SLIDE_TITLE.get((src, pid), p['title'])
            if (src, pid) == ('backend', 23):  # 호출 알림(notify 레인)만, 결과별 두 줄
                base = 'sum(rate(notification_job_results_total{job="catchtable-backend",run="$run",lane="notify",result="%s"}[$__rate_interval]))'
                p['targets'] = [{'expr': base % 'SENT', 'legendFormat': '전달 성공', 'refId': 'A'},
                                {'expr': base % 'NO_CONNECTION', 'legendFormat': '전달 실패 (연결 없음)', 'refId': 'B'}]
            for tg, lg in zip(p.get('targets', []), SLIDE_LEGEND.get((src, pid), [])):
                tg['legendFormat'] = lg
        else:
            p['title'] = f"{p['title']} [{src}#{pid}]"
        dflt = p.setdefault('fieldConfig', {}).setdefault('defaults', {})
        dflt['min'] = 0
        if ymax is None and auto and auto.get(i) is not None: ymax = auto[i]
        if ymax is not None: dflt['max'] = ymax
        panels.append(p)
    dash = {'uid': f'cth-{topic}' + ('-slide' if SLIDE else ''), 'title': f'cth {topic}' + (' slide' if SLIDE else ''), 'panels': panels, 'schemaVersion': 39, 'timezone': 'Asia/Seoul',
            'templating': {'list': [{'name': 'run', 'type': 'textbox', 'query': ''}]}}
    call('POST', '/api/dashboards/db', {'dashboard': dash, 'overwrite': True})
    return panels


def same_axis(topic, runs, panels):
    """비교할 회차 전체에서 패널마다 최대값을 구해 Y축 최대로 쓴다(전후 PNG가 같은 축)."""
    a, b = window(topic); out = {}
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


def window(topic):  # WIN="-5,50"으로 바꿀 수 있다(장면 하나만 그릴 때)
    w = os.environ.get('WIN')
    return tuple(float(x) for x in w.split(',')) if w else WINDOW[topic]


def start_of(run, topic):
    if topic == 'redis-outage': return float(open(f'{run}/k6_start_at').read())
    if topic == 'notification':  # SCENE=<장면>이면 그 장면 시작 기준
        marks = [l.split() for l in open(f'{run}/scenes.txt')]
        return float(next(t for n, t in marks if n == os.environ.get('SCENE', marks[0][0])))
    meta = dict(l.split('=', 1) for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('load_start='))
    return float(meta['load_start'])


def render(topic, run):
    t = start_of(run, topic); a, b = window(topic)
    run_id = next(l.split('=', 1)[1] for l in open(f'{run}/meta.txt').read().split('\n') if l.startswith('run_id='))
    pdir = (f'{run}/panels-slide' if SLIDE else f'{run}/panels') + (f"-{os.environ['SCENE']}" if os.environ.get('SCENE') else '')  # 장면 창은 따로 둔다
    os.makedirs(pdir, exist_ok=True)

    def one(i, src, pid):
        q = urllib.parse.urlencode({'orgId': 1, 'panelId': i + 1, 'from': int((t + a) * 1000), 'to': int((t + b) * 1000),
                                    'width': 1000, 'height': 360, 'tz': 'Asia/Seoul', 'var-run': run_id,
                                    'theme': 'light' if SLIDE else 'dark'})
        png = call('GET', f'/render/d-solo/cth-{topic}' + ('-slide' if SLIDE else '') + f'/x?{q}')
        open(f'{pdir}/{i + 1:02d}-{src}-{pid}.png', 'wb').write(png)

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
        pdir = (f'{run}/panels-slide' if SLIDE else f'{run}/panels') + (f"-{os.environ['SCENE']}" if os.environ.get('SCENE') else '')  # 장면 창은 따로 둔다
        if not redo and len([f for f in os.listdir(pdir) if f.endswith('.png')] if os.path.isdir(pdir) else []) == len(PANELS[topic]):
            continue
        render(topic, run)
        print('rendered', run, flush=True)
