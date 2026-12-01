// 새 앱 서버 워밍업 (#675). ASG 수명 주기 훅 대기 단계에서 서버 안의 k6 컨테이너가 localhost로 부른다.
// 판매와 같은 쓰기 경로를 동시 처리 상한(ADR-0011)에 걸리지 않는 세기로 부른다. 조건은 docs/testing/jvm-warmup.md.
// 대상(드롭, 팬미팅 행사, 공연, 경매)은 warmup.sh가 서버마다 새로 만들어 환경 변수로 넘긴다. 데모 대상은 부르지 않는다.
// 토큰은 앱과 같은 JWT 비밀값으로 여기서 서명한다(sub, role, iat, exp). 비밀값은 파일과 로그에 남기지 않는다.
// 기본 세기는 통합 회차 REHEARSAL=2 합계(4대)의 4분의 1이다: 드롭 8명/s, 팬미팅 17건/s, 티켓팅 10명/s(결제 0.5건/s), 경매 10건/s.
// 드롭은 결제하지 않고 점유를 해제한다. 숨길 때 드롭을 CANCELLED로 바꾸면 결제된 점유가 매일 밤 환불 대상이 되는데,
//   가짜 PG는 서버 메모리라 다른 서버의 결제를 거절해 환불이 끝나지 않는다. 결제 코드는 티켓팅 결제가 데운다.
// 경매는 판매자 계정으로 입찰해 잠금 안에서 BID_BY_SELLER로 거절되게 한다. 받아들여진 입찰이 있으면 경매를 숨길 수 없다
//   (숨기기 상태가 없고 마감된 경매는 전체 목록에 남는다). 입찰 저장과 크레딧 홀드 경로는 데우지 않는다.
import http from 'k6/http';
import crypto from 'k6/crypto';
import encoding from 'k6/encoding';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { Counter } from 'k6/metrics';

const env = (k, d) => (__ENV[k] === undefined || __ENV[k] === '' ? d : __ENV[k]);
const num = (k, d) => { const v = Number(env(k, d)); if (!Number.isFinite(v)) throw new Error(`${k} must be a number`); return v; };
const BASE = env('BASE_URL', 'http://127.0.0.1:8080');
const SECRET = env('JWT_SECRET', '');
if (SECRET.length < 32) throw new Error('JWT_SECRET (32+ bytes) is required');
const DURATION = env('DURATION', '150s');
const PAY = env('PAY', '0') === '1'; // warmup.sh가 PG_PROVIDER=fake일 때만 1을 준다
const DROP_ID = num('DROP_ID'), VARIANTS = env('VARIANT_IDS', '').split(',').filter(Boolean).map(Number);
const FM_ID = num('FM_EVENT_ID'), PERF_ID = num('PERFORMANCE_ID'), AU_ID = num('AUCTION_ID'), SELLER = num('ORGANIZER_ID');
const AU_START = num('AUCTION_START_PRICE', 10000), AU_INC = num('AUCTION_INCREMENT', 100);
const RATE = { drop: num('DROP_RATE', 8), fm: num('FM_RATE', 17), tk: num('TK_RATE', 10), au: num('AU_RATE', 10) };
const TK_PAY_EVERY = num('TK_PAY_EVERY', 20); // 티켓팅 결제는 선점 20건에 1건(0.5건/s)
// 워밍업 전용 계정 범위(시드 계정 user90001~99999). 대상이 서버마다 새것이라 서버 사이에 나누지 않는다.
const USERS = { drop: [90001, 2000], fm: [92001, 3000], tk: [95001, 2000], au: [97001, 3000] };
if (VARIANTS.length === 0) throw new Error('VARIANT_IDS is required');

const ok = new Counter('warmup_ok');             // 2xx
const rejected = new Counter('warmup_rejected'); // 4xx (업무 거절: 품절, 입찰가 부족 등)
const busy = new Counter('warmup_busy');         // 503 수 (SERVER_BUSY, DROP_QUEUE_BUSY 포함)
const errors = new Counter('warmup_error');      // 5xx(503 제외), 연결 실패, 시간 초과

const scenario = (fn, rate, vus) => ({
  executor: 'constant-arrival-rate', exec: fn, rate, timeUnit: '1s', duration: DURATION,
  preAllocatedVUs: vus, maxVUs: vus * 4,
});
export const options = {
  scenarios: {
    drop: scenario('drop', RATE.drop, 40),
    fm: scenario('fm', RATE.fm, 20),
    tk: scenario('tk', RATE.tk, 20),
    au: scenario('au', RATE.au, 10),
  },
  // 태그별 수를 요약에 남기려고 하위 지표를 선언한다. 판정 기준이 아니다(count>=0은 늘 통과).
  thresholds: Object.fromEntries([
    ...['drop:enter', 'drop:poll', 'drop:reserve', 'drop:release', 'fm:apply', 'tk:seats', 'tk:seat_status',
      'tk:availability', 'tk:hold', 'tk:release', 'tk:checkout', 'tk:pay_prepare', 'tk:pay_confirm', 'au:bid']
      .flatMap((k) => { const [d, s] = k.split(':'); return [`warmup_ok{domain:${d},step:${s}}`, `warmup_busy{domain:${d},step:${s}}`, `warmup_error{domain:${d},step:${s}}`, `warmup_rejected{domain:${d},step:${s}}`]; }),
  ].map((k) => [k, ['count>=0']])),
  setupTimeout: '30s', teardownTimeout: '10s', summaryTrendStats: ['p(50)', 'p(95)', 'max'],
  discardResponseBodies: false, noConnectionReuse: false,
};
http.setResponseCallback(http.expectedStatuses({ min: 200, max: 499 }));

const iat = Math.floor(Date.now() / 1000);
const b64 = (s) => encoding.b64encode(s, 'rawurl');
const header = b64(JSON.stringify({ alg: 'HS256' }));
const tokens = {};
function token(id) {
  if (!tokens[id]) {
    const role = id === SELLER ? 'ORGANIZER' : 'USER';
    const body = `${header}.${b64(JSON.stringify({ sub: String(id), role, iat, exp: iat + 3600 }))}`;
    tokens[id] = `${body}.${crypto.hmac('sha256', SECRET, body, 'base64rawurl')}`;
  }
  return tokens[id];
}
const user = (domain, n) => USERS[domain][0] + (n % USERS[domain][1]);
const hdr = (id, key) => ({ headers: Object.assign({ Authorization: `Bearer ${token(id)}`, 'Content-Type': 'application/json' }, key ? { 'Idempotency-Key': key } : {}), timeout: '10s' });
const json = (r) => { try { return r.json(); } catch (e) { return {}; } };

let rejectLogs = 0, busyLogs = 0; // VU마다 앞 20건만 남긴다. 503은 시작 뒤 몇 초인지 남긴다
function record(domain, step, r) {
  const t = { domain, step };
  if (r.status === 0 || (r.status >= 500 && r.status !== 503)) errors.add(1, t);
  else if (r.status === 503) { busy.add(1, t); if (busyLogs++ < 20) console.warn(`busy ${domain}/${step} t+${Math.round((Date.now() - exec.scenario.startTime) / 1000)}s ${json(r).code || ''}`); }
  else if (r.status >= 400) { rejected.add(1, t); if (rejectLogs++ < 20) console.warn(`rejected ${domain}/${step} ${r.status} ${json(r).code || ''}`); }
  else ok.add(1, t);
  return r;
}
const waitFor = (r, fallback) => {
  const b = json(r);
  const ms = b.pollAfterMs || b.retryAfterMs || (Number(r.headers['Retry-After']) * 1000) || fallback;
  return Math.min(Math.max(ms, 200), 5000) / 1000;
};
// 판매와 같은 결제 두 단계. 가짜 PG에서만 부른다.
function pay(domain, id, payableType, payableId) {
  const p = record(domain, 'pay_prepare', http.post(`${BASE}/api/payments`, JSON.stringify({ payableType, payableId }),
    hdr(id, `warmup-${domain}-pay-${payableId}`)));
  const body = json(p);
  if ((p.status !== 200 && p.status !== 201) || !body.pgOrderId) return;
  record(domain, 'pay_confirm', http.post(`${BASE}/api/payments/confirm`,
    JSON.stringify({ paymentKey: `warmup-key-${domain}-${payableId}`, orderId: body.pgOrderId, amount: body.amount }),
    Object.assign(hdr(id), { timeout: '30s' })));
}

export function setup() {
  // 대상이 읽히는지는 warmup.sh가 이미 확인했다. 여기서는 좌석 목록만 받아 반복마다 다른 좌석을 고른다.
  const r = http.get(`${BASE}/api/performances/${PERF_ID}/seats`, hdr(user('tk', 0)));
  const seats = r.status === 200 ? json(r) : [];
  const avail = Array.isArray(seats) ? seats.filter((s) => s.status === 'AVAILABLE').map((s) => s.seatId) : [];
  if (avail.length < 500) throw new Error(`performance ${PERF_ID}: ${avail.length} available seats`);
  console.log(`warmup targets drop=${DROP_ID} variants=${VARIANTS.join(',')} fm=${FM_ID} performance=${PERF_ID} auction=${AU_ID} seats=${avail.length} pay=${PAY}`);
  return { seats: avail };
}

// 드롭: 진입, 상태 조회(입장 허가까지), 점유, 점유 해제
export function drop() {
  const n = exec.scenario.iterationInTest, id = user('drop', n), variantId = VARIANTS[n % VARIANTS.length];
  const deadline = Date.now() + 60000;
  let e = record('drop', 'enter', http.post(`${BASE}/api/drops/${DROP_ID}/queue/entries`, JSON.stringify({ variantId }), hdr(id)));
  while (e.status === 503 && Date.now() < deadline) { sleep(waitFor(e, 1000)); e = record('drop', 'enter', http.post(`${BASE}/api/drops/${DROP_ID}/queue/entries`, JSON.stringify({ variantId }), hdr(id))); }
  if (e.status !== 200 && e.status !== 201) return;
  let st = json(e).status, last = e;
  while (st !== 'ADMITTED' && Date.now() < deadline) {
    sleep(waitFor(last, 1000));
    last = record('drop', 'poll', http.get(`${BASE}/api/drops/${DROP_ID}/queue/me`, hdr(id)));
    if (last.status === 200) st = json(last).status; else if (last.status !== 503) return;
    if (st !== 'ADMITTED' && st !== 'WAITING' && last.status === 200) return;
  }
  if (st !== 'ADMITTED') return;
  const r = record('drop', 'reserve', http.post(`${BASE}/api/drops/${DROP_ID}/reservations`,
    JSON.stringify({ variantId, recipient: `워밍업${id}`, phone: '010-0000-0000', address: '워밍업 전용' }), hdr(id, `warmup-${DROP_ID}-${id}`)));
  const rid = json(r).reservationId;
  if ((r.status === 200 || r.status === 201) && rid) record('drop', 'release', http.post(`${BASE}/api/drops/${DROP_ID}/reservations/${rid}/cancel`, null, hdr(id)));
}

// 팬미팅: 응모
export function fm() {
  const id = user('fm', exec.scenario.iterationInTest);
  record('fm', 'apply', http.post(`${BASE}/api/fan-meetings/${FM_ID}/applications`, null, hdr(id)));
}

// 티켓팅: 좌석 화면(목록, 상태, 예매 가능 여부), 선점, 일부만 결제하고 나머지는 해제.
// 데모 DB 배치가 1,000석뿐이라 해제해서 좌석을 다시 쓴다. 한 바퀴 뒤 결제된 좌석에 걸린 선점은 409로 끝난다.
export function tk(data) {
  const n = exec.scenario.iterationInTest, id = user('tk', n);
  record('tk', 'seats', http.get(`${BASE}/api/performances/${PERF_ID}/seats`, hdr(id)));
  record('tk', 'seat_status', http.get(`${BASE}/api/performances/${PERF_ID}/seats/status`, hdr(id)));
  record('tk', 'availability', http.get(`${BASE}/api/performances/${PERF_ID}/booking-availability`, hdr(id)));
  const seatId = data.seats[n % data.seats.length];
  const h = record('tk', 'hold', http.post(`${BASE}/api/ticket-reservations`, JSON.stringify({ performanceId: PERF_ID, seatIds: [seatId] }),
    hdr(id, `warmup-${PERF_ID}-${id}`)));
  const rid = json(h).reservationId;
  if (h.status !== 201 || !rid) return;
  if (!PAY || n % TK_PAY_EVERY !== 0) { record('tk', 'release', http.del(`${BASE}/api/ticket-reservations/${rid}`, null, hdr(id))); return; }
  const c = record('tk', 'checkout', http.post(`${BASE}/api/ticket-reservations/${rid}/checkout`, null, hdr(id)));
  if (c.status === 200) pay('tk', id, 'TICKET', rid);
}

// 경매: 판매자 입찰. 미리 검사를 통과하고(금액은 최소 이상) 행 잠금 뒤 BID_BY_SELLER 409로 롤백된다
export function au() {
  const n = exec.scenario.iterationInTest;
  record('au', 'bid', http.post(`${BASE}/api/auctions/${AU_ID}/bids`, JSON.stringify({ amount: AU_START + AU_INC * (n + 1) }),
    hdr(SELLER, `warmup-${AU_ID}-${n}`)));
}

export function handleSummary(data) {
  const pick = (name) => Object.fromEntries(Object.entries(data.metrics).filter(([k, v]) => k.startsWith(`${name}{`) && v.values.count > 0)
    .map(([k, v]) => [k.slice(name.length), v.values.count]));
  const out = { ok: pick('warmup_ok'), rejected: pick('warmup_rejected'), busy: pick('warmup_busy'), error: pick('warmup_error'),
    http_reqs: data.metrics.http_reqs ? data.metrics.http_reqs.values.count : 0,
    duration_p95_ms: data.metrics.http_req_duration ? data.metrics.http_req_duration.values['p(95)'] : null };
  return { stdout: `${JSON.stringify(out)}\n`, [env('SUMMARY_PATH', '/out/warmup-summary.json')]: JSON.stringify(out, null, 1) };
}
