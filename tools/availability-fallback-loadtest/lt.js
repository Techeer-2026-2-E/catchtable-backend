// 예약 가능 조회 부하. 키는 (매장, 날짜, 인원)을 쏠린 분포로 뽑고 시드를 고정해 회차마다 같은 순서를 쓴다.
import http from 'k6/http';
import { randomSeed } from 'k6';

const APPS = __ENV.APPS.split(',');
const STORE_MIN = Number(__ENV.STORE_MIN);
const STORES = 200, DAYS = 31;
const MODE = __ENV.MODE;            // calibrate | run
const RATE = Number(__ENV.RATE || 0);

// 매장: Zipf(s=1) 인기 순위. 날짜: 1/(d+1)로 가까운 날 위주. 인원: 2인 50%, 4인 25%, 1·3·5·6인 각 6.25%.
function cdf(weights) { const t = weights.reduce((a, b) => a + b, 0); let c = 0; return weights.map(w => (c += w / t)); }
const STORE_CDF = cdf([...Array(STORES).keys()].map(r => 1 / (r + 1)));
const DAY_CDF = cdf([...Array(DAYS).keys()].map(d => 1 / (d + 1)));
const PARTY = [[2, 0.5], [4, 0.25], [1, 0.0625], [3, 0.0625], [5, 0.0625], [6, 0.0625]];
const PARTY_CDF = cdf(PARTY.map(p => p[1]));
const pick = c => { const u = Math.random(); let i = 0; while (i < c.length - 1 && u > c[i]) i++; return i; };

const seoulToday = Date.now() + 9 * 3600e3;
const dates = [...Array(DAYS).keys()].map(d => new Date(seoulToday + d * 86400e3).toISOString().slice(0, 10));

const stage = (exec, start, duration) => ({ executor: 'constant-arrival-rate', rate: RATE, timeUnit: '1s',
  duration, startTime: start, preAllocatedVUs: 50, maxVUs: 50, exec, tags: { phase: exec } });

export const options = MODE === 'calibrate'
  ? { discardResponseBodies: true, systemTags: ['status', 'scenario'], scenarios: {
      warm: { executor: 'constant-vus', vus: 50, duration: '10s', exec: 'warm', tags: { phase: 'warm' } },
      healthy: { executor: 'constant-vus', vus: 50, duration: '15s', startTime: '10s', exec: 'healthy', tags: { phase: 'healthy' } } } }
  : { discardResponseBodies: true, systemTags: ['status', 'scenario'], scenarios: {
      warm: stage('warm', '0s', '10s'), healthy: stage('healthy', '10s', '15s'), outage: stage('outage', '27s', '30s') } };

let seeded = false;
function hit() {
  if (!seeded) { randomSeed(1000 + __VU); seeded = true; }
  const store = STORE_MIN + pick(STORE_CDF), date = dates[pick(DAY_CDF)], party = PARTY[pick(PARTY_CDF)][0];
  const app = APPS[(__VU + __ITER) % APPS.length];
  http.get(`${app}/api/user/stores/${store}/availability?date=${date}&partySize=${party}`, { tags: { name: 'availability' }, timeout: '10s' });
}
export const warm = hit, healthy = hit, outage = hit;
