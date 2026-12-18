// 예약 가능 조회 Redis 장애 부하(tools/availability-fallback-loadtest/lt.js 확장).
// 구간: 준비 0~10초, 정상 10~25초, 장애 26~56초(run.sh가 26초에 넣고 56초에 되돌린다), 복구 56~86초.
// 조회는 쏠린 분포로 뽑고 시드를 고정한다. 쓰기는 선점(hold)을 만들고 성공하면 바로 해제한다.
import http from 'k6/http';
import { randomSeed } from 'k6';

const APPS = __ENV.APPS.split(',');
const STORE_MIN = Number(__ENV.STORE_MIN), CUST_MIN = Number(__ENV.CUST_MIN);
const STORES = 200, DAYS = 31, CUSTS = 2000;
const MODE = __ENV.MODE;            // calibrate | run
const RATE = Number(__ENV.RATE || 0), WRITE_RATE = Number(__ENV.WRITE_RATE || 10);

function cdf(weights) { const t = weights.reduce((a, b) => a + b, 0); let c = 0; return weights.map(w => (c += w / t)); }
const STORE_CDF = cdf([...Array(STORES).keys()].map(r => 1 / (r + 1)));
const DAY_CDF = cdf([...Array(DAYS).keys()].map(d => 1 / (d + 1)));
const PARTY = [[2, 0.5], [4, 0.25], [1, 0.0625], [3, 0.0625], [5, 0.0625], [6, 0.0625]];
const PARTY_CDF = cdf(PARTY.map(p => p[1]));
const pick = c => { const u = Math.random(); let i = 0; while (i < c.length - 1 && u > c[i]) i++; return i; };

const seoulToday = Date.now() + 9 * 3600e3;
const dates = [...Array(DAYS).keys()].map(d => new Date(seoulToday + d * 86400e3).toISOString().slice(0, 10));

const stage = (exec, start, duration, rate, vus) => ({ executor: 'constant-arrival-rate', rate, timeUnit: '1s',
  duration, startTime: start, preAllocatedVUs: vus, maxVUs: vus, exec, tags: { phase: exec.replace('w_', '') } });
const PHASES = [['warm', '0s', '10s'], ['healthy', '10s', '15s'], ['outage', '26s', '30s'], ['recovery', '56s', '30s']];

const scenarios = {};
if (MODE === 'calibrate') {
  scenarios.warm = { executor: 'constant-vus', vus: 50, duration: '10s', exec: 'warm', tags: { phase: 'warm' } };
  scenarios.healthy = { executor: 'constant-vus', vus: 50, duration: '15s', startTime: '10s', exec: 'healthy', tags: { phase: 'healthy' } };
} else {
  for (const [p, s, d] of PHASES) {
    scenarios[p] = stage(p, s, d, RATE, Number(__ENV.VUS || 50));
    scenarios['w_' + p] = stage('w_' + p, s, d, WRITE_RATE, 20);
  }
}
export const options = { discardResponseBodies: true, systemTags: ['status', 'scenario', 'name'], scenarios };

let seeded = false;
function read() {
  if (!seeded) { randomSeed(1000 + __VU); seeded = true; }
  const store = STORE_MIN + pick(STORE_CDF), date = dates[pick(DAY_CDF)], party = PARTY[pick(PARTY_CDF)][0];
  const app = APPS[(__VU + __ITER) % APPS.length];
  http.get(`${app}/api/user/stores/${store}/availability?date=${date}&partySize=${party}`, { tags: { name: 'availability' }, timeout: '10s' });
}

// 1~20일 뒤 11:00~20:45(15분 단위) 2인 선점. 이용 60분이라 22:00 마감 안에 끝난다.
function write() {
  const store = STORE_MIN + Math.floor(Math.random() * STORES);
  const day = new Date(seoulToday + (1 + Math.floor(Math.random() * 20)) * 86400e3).toISOString().slice(0, 10);
  const m = 11 * 60 + 15 * Math.floor(Math.random() * 40);
  const at = `${day}T${String(Math.floor(m / 60)).padStart(2, '0')}:${String(m % 60).padStart(2, '0')}:00+09:00`;
  const headers = { 'Content-Type': 'application/json', 'X-Member-Id': String(CUST_MIN + Math.floor(Math.random() * CUSTS)) };
  const app = APPS[__ITER % APPS.length];
  const r = http.post(`${app}/api/user/reservations/holds`, JSON.stringify({ storeId: store, reservationStartAt: at, partySize: 2 }),
    { headers, tags: { name: 'hold' }, timeout: '10s', responseType: 'text' });
  if (r.status === 201) {
    http.del(`${app}/api/user/reservations/holds/${r.json('holdId')}`, null, { headers, tags: { name: 'release' }, timeout: '10s' });
  }
}
export const warm = read, healthy = read, outage = read, recovery = read;
export const w_warm = write, w_healthy = write, w_outage = write, w_recovery = write;
