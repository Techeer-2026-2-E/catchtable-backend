"""전후 비교 표. lab 폴더에서: python3 compare.py <topic> <도입 전 variant> <끔 variant> <켬 variant> [지표,...]
→ ../results/<topic>/compare-<켬 variant>.md. 칸은 세 회차의 "중앙값 (최소~최대)"이고, 조건(앱 수·경우)마다 표 한 줄씩이다.
report.py를 먼저 돌려 summary-runs.csv를 만든다. 지표를 주지 않으면 report.py의 핵심 지표(KEY)를 쓴다."""
import csv, statistics, sys

if len(sys.argv) < 5: sys.exit(__doc__)
topic, variants = sys.argv[1], sys.argv[2:5]
root = f'../results/{topic}'
src = open('report.py').read()  # report.py의 핵심 지표(KEY) 정의만 가져온다
ns = {}
exec(src[src.index('KEY = {'):src.index('rows = []')], ns)
metrics = sys.argv[5].split(',') if len(sys.argv) > 5 else ns['KEY'][topic]

rows = list(csv.DictReader(open(f'{root}/summary-runs.csv')))
groups = {}
for r in rows:
    groups.setdefault((r['variant'], r['condition']), []).append(r)


def cell(variant, cond, col):
    rs = groups.get((variant, cond))
    if not rs: return '미측정'
    vals = []
    for r in rs:
        try: vals.append(float(r[col]))
        except (TypeError, ValueError): return ' / '.join(r[col] or '-' for r in rs)
    med = statistics.median(vals)
    f = lambda x: f'{x:,.4g}' if abs(x) < 1000 else f'{x:,.0f}'
    return f'{f(med)} ({f(min(vals))}~{f(max(vals))})'


conds = sorted({c for v, c in groups if v in variants})
NOTES = {'waiting': ['`number_event_n`, `event_before_poll`은 번호 발급 이벤트가 다음 재조회보다 먼저 도착한 구독자 수다. '
                     '`event_any`, `issue_to_event_*`가 없는 회차(4864dff 첫 측정까지)는 부하 생성기가 재조회로 번호를 받으면 구독을 바로 닫아 늦은 이벤트를 세지 못했다.',
                     '구독자는 폭주 고객의 20%(`sse_subscribers`), 그중 202를 받은 수는 `sse_subscribers_accepted`다.']}
out = [f'# {topic} 전후 비교: {variants[0]} / {variants[1]} / {variants[2]}', '',
       '칸은 세 회차의 중앙값 (최소~최대). "도입 전"은 origin/dev(또는 지정한 기준) JAR, "끔"과 "켬"은 같은 feat/hardening JAR의 스위치 끔·켬이다.', '']
out += [f'- {n}' for n in NOTES.get(topic, [])] + ([''] if topic in NOTES else [])
for col in metrics:
    out += [f'## {col}', '', '| 조건 | 도입 전 | 끔 | 켬 |', '| --- | --- | --- | --- |']
    out += [f'| {c} | ' + ' | '.join(cell(v, c, col) for v in variants) + ' |' for c in conds]
    out.append('')
dest = f'{root}/compare-{variants[2]}.md'
open(dest, 'w').write('\n'.join(out))
print(dest)
