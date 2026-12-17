import http from 'k6/http';
import { Counter, Trend } from 'k6/metrics';
import exec from 'k6/execution';
import { SharedArray } from 'k6/data';

// Closed-loop reserve load. Each iteration uses a distinct synthetic user.
// Env: ACTIVITY_ID, USERS_CSV, VUS, DURATION, USER_OFFSET, RUN_TAG, QUANTITY, SUMMARY_PATH
const ACTIVITY_ID = __ENV.ACTIVITY_ID;
const VUS = parseInt(__ENV.VUS || '100');
const DURATION = __ENV.DURATION || '30s';
const USER_OFFSET = parseInt(__ENV.USER_OFFSET || '0');
const RUN_TAG = __ENV.RUN_TAG || '00000000';
const QUANTITY = parseInt(__ENV.QUANTITY || '1');
const ITERATIONS = parseInt(__ENV.ITERATIONS || '0'); // >0 => per-vu-iterations (burst)

const users = new SharedArray('users', function () {
  return open(__ENV.USERS_CSV).trim().split('\n').slice(1).map(l => {
    const i = l.indexOf(',');
    return { id: l.slice(0, i), token: l.slice(i + 1) };
  });
});
const perVu = Math.floor((users.length - USER_OFFSET) / VUS);

export const options = {
  scenarios: {
    reserve: ITERATIONS > 0
      ? { executor: 'per-vu-iterations', vus: VUS, iterations: ITERATIONS, maxDuration: '10m' }
      : { executor: 'constant-vus', vus: VUS, duration: DURATION },
  },
  summaryTrendStats: ['avg', 'min', 'med', 'p(90)', 'p(95)', 'p(99)', 'max'],
  discardResponseBodies: false,
  noConnectionReuse: false,
};

const cAccepted = new Counter('biz_accepted');
const cSoldOut = new Counter('biz_sold_out');
const cRateDb = new Counter('biz_rate_limited_db');
const cDuplicate = new Counter('biz_duplicate');
const cTokenBucket = new Counter('biz_token_bucket_reject');
const cApiFail = new Counter('biz_api_fail');
const cHttpErr = new Counter('biz_http_error');
const cOther = new Counter('biz_other');
const cSkipped = new Counter('biz_skipped_no_user');
const tAccepted = new Trend('lat_accepted_ms', true);
const tSoldOut = new Trend('lat_sold_out_ms', true);
const tAll = new Trend('lat_all_ms', true);

function uuidFromCounter(n) {
  const hex = n.toString(16).padStart(12, '0');
  return `${RUN_TAG}-0000-4000-8000-${hex}`;
}

export default function () {
  const vu = exec.vu.idInTest; // 1-based
  const iter = exec.vu.iterationInScenario;
  const idx = USER_OFFSET + (vu - 1) * perVu + iter;
  if (iter >= perVu || idx >= users.length) { cSkipped.add(1); return; }
  const user = users[idx];
  const counter = (vu - 1) * 1000000 + iter;
  const res = http.post(
    `http://127.0.0.1:18081/api/v1/activities/${ACTIVITY_ID}/reserve`,
    JSON.stringify({ quantity: QUANTITY }),
    { headers: { 'Content-Type': 'application/json', authorization: user.token, 'Idempotency-Key': uuidFromCounter(counter) },
      timeout: '30s' });
  const d = res.timings.duration;
  tAll.add(d);
  const body = res.body || '';
  if (res.status !== 200) { cHttpErr.add(1); return; }
  if (body.includes('"status":"PROCESSING"')) { cAccepted.add(1); tAccepted.add(d); }
  else if (body.includes('"failureCode":"SOLD_OUT"')) { cSoldOut.add(1); tSoldOut.add(d); }
  else if (body.includes('"failureCode":"RATE_LIMITED"')) { cRateDb.add(1); }
  else if (body.includes('"failureCode":"DUPLICATE_USER"')) { cDuplicate.add(1); }
  else if (body.includes('"success":false')) {
    if (body.includes('请求过于频繁')) cTokenBucket.add(1); else cApiFail.add(1);
  } else { cOther.add(1); }
}

export function handleSummary(data) {
  const out = {};
  for (const [name, m] of Object.entries(data.metrics)) {
    out[name] = m.values;
  }
  const path = __ENV.SUMMARY_PATH || 'k6-summary.json';
  return { [path]: JSON.stringify(out, null, 1), stdout: `\nrequests=${out.http_reqs ? out.http_reqs.count : 0} accepted=${out.biz_accepted ? out.biz_accepted.count : 0}\n` };
}
