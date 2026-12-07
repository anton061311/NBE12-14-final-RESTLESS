// 티켓팅 시나리오 공통 실행 로직. 시나리오 파일에서 종류를 지정한다.
import http from 'k6/http';
import exec from 'k6/execution';
import { fail, sleep } from 'k6';
import { runPoll } from './poll-logic.js';
import { runHold } from './hold-logic.js';
import { runCheckout } from './checkout-logic.js';
import { runQueue, enterAndWait } from './queue-logic.js';
import { SharedArray } from 'k6/data';
import { Counter, Trend, Rate } from 'k6/metrics';

export function createRuntime(mode, fixedEntry = null, fixedMixedHold = null) {
const base = (__ENV.BASE_URL || '').replace(/\/$/, '');
const management = (__ENV.MANAGEMENT_URL || '').replace(/\/$/, '');
for (const value of [base, ...(management ? [management] : [])]) {
  if (!/^https?:\/\/[a-z0-9.-]+(?::\d+)?$/i.test(value))
    throw new Error('BASE_URL and MANAGEMENT_URL must be HTTP or HTTPS origins');
}
// BASE_URLS(쉼표 목록)로 사용자를 여러 앱 서버에 번갈아 보낸다(ALB 없이 서버 여러 대). 비우면 BASE_URL 하나다.
// 준비 요청과 계정 장부는 BASE_URL 기준이다.
const bases = (__ENV.BASE_URLS || base).split(',').map(v => v.trim().replace(/\/$/, ''));
if (bases.some(v => !/^https?:\/\/[a-z0-9.-]+(?::\d+)?$/i.test(v)) || new Set(bases).size !== bases.length || !bases.includes(base))
  throw new Error('BASE_URLS must be distinct HTTP or HTTPS origins including BASE_URL');
function positive(name, fallback) {
  const n = Number(__ENV[name] || fallback);
  if (!Number.isSafeInteger(n) || n < 1) throw new Error(`${name} must be a positive integer`);
  return n;
}
if (!['poll', 'page', 'distributed', 'hot', 'overlap', 'replay', 'mixed', 'checkout', 'queue'].includes(mode)) throw new Error('invalid MODE');
// queue: 대기열을 거쳐 예매한다(ADR-0010). 서버에서 restless.ticketing.queue.enabled=true여야 한다.
const holdAttemptsPerUser = positive('HOLD_ATTEMPTS', 2);
const queueCheckout = (__ENV.QUEUE_CHECKOUT || '1') === '1';
// 한 사용자가 입장권을 받을 때까지 기다리는 상한. 넘으면 queue_timeout으로 센다.
const queueMaxWaitMs = positive('QUEUE_MAX_WAIT_SECONDS', 180) * 1000;
const performanceId = positive('PERFORMANCE_ID', 0);
// checkout은 사용자마다 좌석 하나를 결제 기한(5분) 동안 쓴다. 도착률로 오래 재면 한 회차 좌석이 모자라므로
// PERFORMANCE_IDS(쉼표 목록)로 여러 회차에 사용자를 번갈아 나눈다. 비우면 PERFORMANCE_ID 하나다.
const performanceIds = (__ENV.PERFORMANCE_IDS || String(performanceId)).split(',').map(v => Number(v.trim()));
if (!performanceIds.length || performanceIds.some(v => !Number.isSafeInteger(v) || v < 1) || new Set(performanceIds).size !== performanceIds.length)
  throw new Error('PERFORMANCE_IDS must be distinct positive integers separated by commas');
if (__ENV.PERFORMANCE_IDS && mode !== 'checkout') throw new Error('PERFORMANCE_IDS is supported for checkout');
if (!performanceIds.includes(performanceId)) throw new Error('PERFORMANCE_IDS must include PERFORMANCE_ID');
const participants = positive('PARTICIPANTS', 100);
const vus = positive('VUS', mode === 'poll' ? participants : 50);
const hotSeats = positive('HOT_SEATS', 1);
const holdParticipants = mode === 'mixed' ? positive('HOLD_PARTICIPANTS', 20) : 0;
// 0이면 바로 출발, 양수면 준비가 끝난 뒤 N초 뒤의 같은 시각에 함께 출발한다(대규모 동시 출발용). 조회·화면 진입·혼합에 적용한다.
const startDelay = Number(__ENV.START_DELAY_SECONDS || 0);
// checkout에서 선점 전에 좌석 화면 진입(좌석·구매 가능 정보)을 함께 보낼지. 1이면 보낸다.
const checkoutPageEntry = (__ENV.CHECKOUT_PAGE_ENTRY || '0') === '1';
// 도착률 모드: ARRIVAL_RATE(초당 사용자)로 ARRIVAL_SECONDS 동안 고르게 들어온다. 반복 하나가 사용자 한 명이다.
// 순간 몰림이 아니라 계속 들어오는 부하에서 처리 한계를 본다. simultaneous, page, mixed, checkout에 쓴다.
const arrivalRate = Number(__ENV.ARRIVAL_RATE || 0);
const arrivalSeconds = Number(__ENV.ARRIVAL_SECONDS || 0);
const arrival = arrivalRate > 0;
if (!Number.isSafeInteger(arrivalRate) || arrivalRate < 0 || arrivalRate > 5000) throw new Error('ARRIVAL_RATE must be an integer from 0 to 5000');
if (arrival && (!Number.isSafeInteger(arrivalSeconds) || arrivalSeconds < 1 || arrivalSeconds > 3600)) throw new Error('ARRIVAL_SECONDS must be an integer from 1 to 3600');
if (arrival && !['poll', 'page', 'mixed', 'checkout', 'queue'].includes(mode)) throw new Error('ARRIVAL_RATE is supported for simultaneous, page, mixed, checkout and queue');
// mixed는 조회자(USERS)와 선점자(HOLD_PARTICIPANTS)를 합친 인원이 도착한다.
if (arrival && participants + holdParticipants !== arrivalRate * arrivalSeconds) throw new Error('arrival mode requires USERS (+ HOLD_PARTICIPANTS for mixed) = ARRIVAL_RATE x ARRIVAL_SECONDS');
// 좌석 응답 검증 수준. full: 본문을 풀어 좌석 수까지 확인. light: 본문을 받지 않고(k6가 풀거나 파싱하지 않음)
// 상태 코드, 압축 헤더, 길이만 확인한다. 부하 발생기 CPU를 줄여 처리량을 잴 때 쓴다.
const seatCheck = __ENV.SEAT_CHECK || 'full';
if (!['full', 'light'].includes(seatCheck)) throw new Error('SEAT_CHECK must be full or light');
if (!Number.isSafeInteger(startDelay) || startDelay < 0 || startDelay > 600) throw new Error('START_DELAY_SECONDS must be an integer from 0 to 600');
const mixedHold = fixedMixedHold || __ENV.MIXED_HOLD || 'hot';
if (mode === 'mixed' && !['hot', 'distributed'].includes(mixedHold)) throw new Error('MIXED_HOLD must be hot or distributed');
const totalUsers = participants + holdParticipants;
const rowOffset = Number(__ENV.ROW_OFFSET || 0);
if (!Number.isSafeInteger(rowOffset) || rowOffset < 0) throw new Error('ROW_OFFSET must be a nonnegative integer');
const setupMode = __ENV.SETUP || 'csv';
const seatEncoding = __ENV.SEAT_ENCODING || 'identity';
if (!['identity', 'gzip'].includes(seatEncoding)) throw new Error('SEAT_ENCODING must be identity or gzip');
if (!['csv', 'self'].includes(setupMode)) throw new Error('SETUP must be csv or self');
if (setupMode === 'self' && totalUsers > 1000) throw new Error('self setup supports at most 1000 seeded users');
const refreshCount = Number(__ENV.REFRESH_COUNT || 0);
if (!Number.isSafeInteger(refreshCount) || refreshCount < 0 || refreshCount > 100) throw new Error('REFRESH_COUNT must be an integer from 0 to 100');
const refreshInterval = positive('REFRESH_INTERVAL_SECONDS', 30);
// 다시 진입(F5) 반복: page에서 첫 진입 뒤 RELOAD_INTERVAL_SECONDS마다 화면 진입을 RELOAD_COUNT번 더 보낸다.
const reloadCount = Number(__ENV.RELOAD_COUNT || 0);
if (!Number.isSafeInteger(reloadCount) || reloadCount < 0 || reloadCount > 100) throw new Error('RELOAD_COUNT must be an integer from 0 to 100');
const reloadInterval = positive('RELOAD_INTERVAL_SECONDS', 5);
if (reloadCount && mode !== 'page') throw new Error('RELOAD_COUNT is supported for page');
if (reloadCount && refreshCount) throw new Error('RELOAD_COUNT cannot be combined with REFRESH_COUNT');
if (seatCheck === 'light' && (refreshCount || !['poll', 'page', 'mixed', 'queue', 'checkout'].includes(mode))) throw new Error('SEAT_CHECK=light is supported for simultaneous, page, mixed, queue and checkout without REFRESH_COUNT');
// 진입 방식은 화면 진입(page, mixed 조회자)에만 적용한다. 좌석 조회(poll)와 선점 시나리오는 항상 동시 출발한다.
const entry = mode === 'page' || mode === 'mixed' ? (fixedEntry || __ENV.POLL_ENTRY || 'spread') : 'simultaneous';
if (!['spread', 'simultaneous'].includes(entry)) throw new Error('POLL_ENTRY must be spread or simultaneous');
if (startDelay && !['poll', 'page', 'mixed'].includes(mode)) throw new Error('START_DELAY_SECONDS is supported for simultaneous, page and mixed');
if (arrival && startDelay) throw new Error('ARRIVAL_RATE cannot be combined with START_DELAY_SECONDS');
const runId = __ENV.RUN_ID;
if (!runId || !/^[a-zA-Z0-9_-]{1,40}$/.test(runId)) throw new Error('RUN_ID is required (1-40 letters, numbers, _ or -)');
if (!arrival && (mode === 'poll' || mode === 'page') && vus !== participants) throw new Error('poll and page require VUS=PARTICIPANTS');
const users = setupMode === 'csv' ? new SharedArray('users', () => {
  const lines = open(__ENV.USERS_CSV || '../../seed/out/users.csv').trim().split('\n');
  const header = lines.shift().trim().split(',');
  const id = header.indexOf('user_id'), token = header.indexOf('access_token');
  if (id < 0 || token < 0) throw new Error('users.csv needs user_id and access_token');
  const list = lines.slice(rowOffset, rowOffset + totalUsers).map(line => { const c = line.trim().split(','); return { id: c[id], token: c[token] }; });
  // 검사는 목록을 만들 때 한 번만 한다. SharedArray는 원소를 꺼낼 때마다 복사하므로
  // VU마다 전체를 훑으면 VU 준비가 인원 x VU 수만큼 느려진다(6만 명 x VU 1,000개에 약 6분).
  if (list.length < totalUsers || list.some(u => !u.id || !u.token) || new Set(list.map(u => u.id)).size !== totalUsers || new Set(list.map(u => u.token)).size !== totalUsers)
    throw new Error('users.csv needs enough distinct user IDs and access tokens');
  return list;
}) : [];
const options = {
  setupTimeout: '10m',
  scenarios: { ticketing: arrival
    ? { executor: 'constant-arrival-rate', rate: arrivalRate, timeUnit: '1s', duration: `${arrivalSeconds}s`,
        // 한 사용자가 끝나기 전에 다음 사용자가 오므로 VU를 넉넉히 둔다. 모자라면 dropped_iterations가 늘어 실패한다.
        // 미리 만드는 VU. 초당 450명에 x5(2,250개)는 만드는 데만 약 7분 걸렸고 실제로는 최대 520개를 썼다(#582).
        // 한 사용자가 머무는 시간(기본 약 2초, F5 반복이면 횟수 x 간격 추가)만큼만 미리 만들고, 모자라면 maxVUs까지 는다.
        // checkout은 요청이 4~5개라 한 사용자가 더 오래 머문다(기본 4초로 둔다).
        // queue는 차례를 기다리는 동안 VU를 쥐므로 인원만큼 미리 만든다. 1,000개만 두면 실행 중에 늘리지 못해
        // 1만 명 중 3,630명이 출발하지 못했다(11-30 서버 4대 측정). VU 준비는 #620 뒤 1만 개도 몇 초다.
        preAllocatedVUs: positive('ARRIVAL_PRE_VUS', mode === 'queue' ? Math.min(participants, 20000)
          : Math.min(arrivalRate * ((mode === 'checkout' ? 4 : 2) + reloadCount * reloadInterval), 1000)),
        maxVUs: positive('ARRIVAL_MAX_VUS', mode === 'queue' ? Math.min(arrivalRate * 120, 20000) : Math.min(arrivalRate * 20, 6000)),
        // queue는 도착이 끝난 뒤에도 입장을 기다리는 사람이 남는다. 기본 30초면 입장에 50~100초 걸리는 실행이 잘리므로
        // 대기 상한(QUEUE_MAX_WAIT_SECONDS)보다 1분 더 기다린다.
        gracefulStop: __ENV.GRACEFUL_STOP || (mode === 'queue' ? `${Math.ceil(queueMaxWaitMs / 1000) + 60}s` : '30s') }
    : ['poll', 'page', 'mixed'].includes(mode)
    ? { executor: 'per-vu-iterations', vus: mode === 'mixed' ? totalUsers : vus, iterations: 1, maxDuration: __ENV.MAX_DURATION || '5m', gracefulStop: __ENV.GRACEFUL_STOP || '30s' }
    : { executor: 'shared-iterations', vus, iterations: participants, maxDuration: __ENV.MAX_DURATION || '5m', gracefulStop: __ENV.GRACEFUL_STOP || '30s' } },
  thresholds: {
    ticket_unexpected: ['rate==0'],
    ...(['poll', 'page', 'mixed'].includes(mode) ? { ticket_seat_encoding_errors: ['rate==0'] } : {}),
    ...(['page', 'mixed'].includes(mode) ? { ticket_availability_requests: ['count>0'], ticket_availability_errors: ['rate==0'] } : {}),
    ...(mode === 'queue' ? {
      // 모든 사용자가 입장권을 받아야 통과한다. 선점 실패(좌석 소진)는 정상 결과로 센다.
      ticket_queue_admitted: [`count==${participants}`],
      ticket_queue_wait_duration: [], ticket_queue_admitted_offset: [], ticket_queue_polls: [], ticket_queue_reentries: [],
      'ticket_page_entry_duration{outcome:ok}': [], 'ticket_page_entry_duration{outcome:error}': [],
      'ticket_hold_duration{outcome:created}': [], 'ticket_hold_duration{outcome:unavailable}': [],
      'ticket_outcomes{outcome:created}': [], 'ticket_outcomes{outcome:prepared}': [], 'ticket_outcomes{outcome:hold_unavailable}': [],
      'ticket_checkout_duration{outcome:ok}': [], 'ticket_payment_prepare_duration{outcome:ok}': [],
    } : {}),
    ...(!['poll', 'page', 'queue'].includes(mode) ? {
      ticket_hold_attempts: [`count==${mode === 'mixed' ? holdParticipants : participants}`],
      ticket_hold_completed: [`count==${mode === 'mixed' ? holdParticipants : participants}`],
      ...(mode === 'replay' ? { ticket_replay_completed: [`count==${participants}`] } : {}),
      'ticket_outcomes{outcome:created}': [],
      'ticket_outcomes{outcome:unavailable}': [],
      'ticket_outcomes{outcome:lock_timeout}': [],
      'ticket_outcomes{outcome:unauthorized}': [],
      'ticket_outcomes{outcome:transport_error}': [],
      'ticket_outcomes{outcome:server_error}': [],
      'ticket_outcomes{outcome:unexpected_400}': [],
      'ticket_outcomes{outcome:unexpected_403}': [],
      'ticket_outcomes{outcome:unexpected_404}': [],
      'ticket_outcomes{outcome:unexpected_409}': [],
      'ticket_outcomes{outcome:replay_ok}': [],
      'ticket_outcomes{outcome:replay_error}': [],
      'ticket_hold_duration{outcome:created}': [],
      'ticket_hold_duration{outcome:unavailable}': [],
      'ticket_hold_duration{outcome:lock_timeout}': [],
      ...(mode === 'replay' ? { 'ticket_hold_duration{outcome:replay_ok}': [] } : {}),
      ...(mode === 'checkout' ? {
        // 중간에 멈추거나 시간이 초과돼도 통과하지 않게 단계별 완료 수를 참가자 수와 맞춘다.
        ticket_checkout_completed: [`count==${participants}`],
        ticket_payment_prepare_completed: [`count==${participants}`],
        'ticket_outcomes{outcome:prepared}': [`count==${participants}`],
        // 화면 진입 실패는 ticket_unexpected로 실행을 실패시킨다.
        ...(checkoutPageEntry ? { 'ticket_page_entry_duration{outcome:ok}': [], 'ticket_page_entry_duration{outcome:error}': [] } : {}),
        'ticket_checkout_duration{outcome:ok}': [], 'ticket_checkout_duration{outcome:lock_timeout}': [], 'ticket_checkout_duration{outcome:error}': [],
        'ticket_payment_prepare_duration{outcome:ok}': [], 'ticket_payment_prepare_duration{outcome:error}': [],
        'ticket_journey_duration{outcome:ok}': [], 'ticket_journey_duration{outcome:error}': [],
      } : {}),
    } : {}),
    ...(mode === 'mixed' ? { ticket_poll_requests: [`count>=${participants}`], ticket_poll_errors: ['rate==0'], ticket_hold_errors: ['rate==0'] } : {}),
    ...(['poll', 'page'].includes(mode) ? { ticket_poll_requests: [`count>=${participants}`], ticket_poll_errors: ['rate==0'] } : {}),
    // 부하 발생기가 목표 유입을 만들었는지: 못 보낸 반복이 없어야 한다.
    ...(arrival ? { dropped_iterations: ['count==0'], 'ticket_arrival_lag': [] } : {}),
    ...(refreshCount && ['poll', 'page', 'mixed'].includes(mode) ? { ticket_refresh_requests: [`count==${participants * refreshCount}`] } : {}),
    ...(reloadCount ? { ticket_page_reloads: [`count==${participants * reloadCount}`], 'ticket_page_reload_duration{outcome:ok}': [], 'ticket_page_reload_duration{outcome:error}': [] } : {}),
    'ticket_poll_duration{outcome:ok}': [],
    'ticket_poll_duration{phase:entry}': [],
    ...(['page', 'mixed'].includes(mode) ? { 'ticket_page_entry_duration{outcome:ok}': [], 'ticket_page_entry_duration{outcome:error}': [] } : {}),
    'ticket_start_offset{phase:entry}': [],
    ...(!['poll', 'page', 'queue'].includes(mode) ? { 'ticket_start_offset{phase:hold}': [] } : {}),
  },
  summaryTrendStats: ['count', 'avg', 'med', 'p(95)', 'p(99)', 'max'],
};
http.setResponseCallback(http.expectedStatuses(200, 201, 409));
const outcomes = new Counter('ticket_outcomes');
const unexpected = new Rate('ticket_unexpected');
const pollErrors = new Rate('ticket_poll_errors');
const holdErrors = new Rate('ticket_hold_errors');
const pollRequests = new Counter('ticket_poll_requests');
const refreshRequests = new Counter('ticket_refresh_requests');
const pageReloads = new Counter('ticket_page_reloads');
// 다시 진입(F5) 한 번의 화면 진입 시간(좌석 + 구매 가능 정보).
const pageReloadLatency = new Trend('ticket_page_reload_duration', true);
const holdAttempts = new Counter('ticket_hold_attempts');
const holdCompleted = new Counter('ticket_hold_completed');
const replayCompleted = new Counter('ticket_replay_completed');
const pollLatency = new Trend('ticket_poll_duration', true);
// 시나리오 시작부터 사용자의 첫 요청 직전까지. 동시 출발이 실제로 지켜졌는지 확인한다.
const startOffset = new Trend('ticket_start_offset', true);
// 도착률 모드에서 예정 시각보다 늦게 출발한 시간. 크면 부하 발생기가 도착률을 만들지 못한 것이다.
const arrivalLag = new Trend('ticket_arrival_lag', true);
const arrivalExtra = new Counter('ticket_arrival_extra_iterations');
// 시나리오 시작(또는 지정 출발 시각)부터 조회자의 화면 진입 응답이 끝날 때까지. mixed에서 선점 출발과 겹쳤는지 본다.
const entryEndOffset = new Trend('ticket_entry_end_offset', true);
const seatGzipResponses = new Counter('ticket_seat_gzip_responses');
const seatEncodingErrors = new Rate('ticket_seat_encoding_errors');
const availabilityRequests = new Counter('ticket_availability_requests');
const availabilityErrors = new Rate('ticket_availability_errors');
const availabilityLatency = new Trend('ticket_availability_duration', true);
const pageEntryLatency = new Trend('ticket_page_entry_duration', true);
const holdLatency = new Trend('ticket_hold_duration', true);
const checkoutLatency = new Trend('ticket_checkout_duration', true);
const prepareLatency = new Trend('ticket_payment_prepare_duration', true);
// checkout: 선점 요청 시작부터 결제 준비 응답까지(화면 진입 제외).
const journeyLatency = new Trend('ticket_journey_duration', true);
const checkoutCompleted = new Counter('ticket_checkout_completed');
// queue: 입장권을 받은 사용자 수, 진입부터 입장권까지 걸린 시간, 시나리오 시작부터 입장권을 받은 시각(최대가 마지막 입장),
// 사용자 한 명의 순번 조회 횟수, 입장권 만료 뒤 다시 진입한 횟수.
const queueAdmitted = new Counter('ticket_queue_admitted');
const queueWait = new Trend('ticket_queue_wait_duration', true);
const queueAdmittedOffset = new Trend('ticket_queue_admitted_offset', true);
const queuePolls = new Trend('ticket_queue_polls');
const queueReentries = new Counter('ticket_queue_reentries');
const prepareCompleted = new Counter('ticket_payment_prepare_completed');
function count(outcome, bad) { outcomes.add(1, { outcome }); unexpected.add(bad); }
function headers(user, key) { return { Authorization: `Bearer ${user.token}`, 'Content-Type': 'application/json', ...(key ? { 'Idempotency-Key': key } : {}) }; }
function seatHeaders(user) { return { ...headers(user), 'Accept-Encoding': seatEncoding }; }
function encodingMatches(res) {
  const actual = (res.headers['Content-Encoding'] || '').toLowerCase();
  return seatEncoding === 'gzip' ? actual === 'gzip' : actual === '' || actual === 'identity';
}
function setup() {
  if (management) {
    const metrics = http.get(`${management}/actuator/prometheus`, { tags: { name: 'setup' } });
    if (metrics.status !== 200) fail(`management probe failed: ${metrics.status}`);
  }
  const activeUsers = [];
  if (setupMode === 'self') {
    for (let id = 1; id <= totalUsers; id++) {
      const login = http.post(`${base}/api/auth/login`, JSON.stringify({ email: `user${String(id).padStart(3, "0")}@fanq.com`, password: __ENV.SEED_PASSWORD || '0000' }), {
        headers: { 'Content-Type': 'application/json' }, tags: { name: 'setup' }, redirects: 0,
      });
      let token; try { token = login.json('accessToken'); } catch (_) { /* invalid response */ }
      if (login.status !== 200 || typeof token !== 'string' || !token) fail(`seed login failed for account ${id}: HTTP ${login.status}`);
      activeUsers.push({ id: String(id), token });
      if (id < totalUsers) sleep(0.1);
    }
    if (new Set(activeUsers.map(u => u.token)).size !== totalUsers) fail('seed logins returned duplicate tokens');
  } else {
    for (const user of users) activeUsers.push(user);
  }
  // queue: 대기열을 켠 서버는 좌석 조회에 입장권을 요구하므로 준비 요청도 먼저 입장권을 받는다(사용자 0번이 번호 하나를 더 쓴다).
  let setupPass = null;
  if (mode === 'queue') {
    const admitted = enterAndWait(base, performanceId, headers, activeUsers[0], 60_000, null);
    if (admitted.outcome !== 'admitted') fail(`queue setup failed: ${admitted.outcome}. Is restless.ticketing.queue.enabled=true?`);
    setupPass = admitted.pass;
  }
  const response = http.get(`${base}/api/performances/${performanceId}/seats`,
    { headers: { ...seatHeaders(activeUsers[0]), ...(setupPass ? { 'Queue-Pass': setupPass } : {}) }, tags: { name: 'setup' } });
  if (response.status !== 200) fail(`seat probe failed: ${response.status}`);
  if (!encodingMatches(response)) fail(`seat probe encoding mismatch: requested ${seatEncoding}, received ${response.headers['Content-Encoding'] || 'identity'}`);
  let seats; try { seats = response.json(); } catch (_) { fail('seat probe did not return JSON'); }
  if (!Array.isArray(seats)) fail('seat probe did not return an array');
  const ids = seats.filter(s => s.status === 'AVAILABLE').map(s => s.seatId);
  if (!seats.length) fail('performance has no seats');
  // checkout은 아래에서 회차마다 빈 좌석을 확인한다.
  if (mode !== 'poll' && mode !== 'page' && mode !== 'checkout' && mode !== 'queue' && !ids.length) fail('no available seats');
  if ((mode === 'distributed' || mode === 'replay') && ids.length < participants) fail('not enough available seats');
  // checkout: 사용자 n은 회차 performanceIds[n % 회차 수]의 빈 좌석 floor(n / 회차 수)번째를 쓴다.
  const checkoutSeats = [];
  if (mode === 'checkout') {
    const perPerformance = Math.ceil(participants / performanceIds.length);
    for (const id of performanceIds) {
      const res = id === performanceId ? response : http.get(`${base}/api/performances/${id}/seats`, { headers: seatHeaders(activeUsers[0]), tags: { name: 'setup' } });
      if (res.status !== 200) fail(`seat probe failed for performance ${id}: ${res.status}`);
      let list; try { list = res.json(); } catch (_) { fail(`seat probe for performance ${id} did not return JSON`); }
      if (!Array.isArray(list) || !list.length) fail(`performance ${id} has no seats`);
      const available = list.filter(s => s.status === 'AVAILABLE').map(s => s.seatId);
      if (available.length < perPerformance) fail(`not enough available seats in performance ${id}: ${available.length} < ${perPerformance}`);
      // VU마다 setup 결과가 복사되므로 쓸 좌석만 싣는다(#574).
      checkoutSeats.push({ id, seatCount: list.length, ids: available.slice(0, perPerformance) });
    }
  }
  if (mode === 'mixed' && mixedHold === 'distributed' && ids.length < holdParticipants) fail('not enough available seats for mixed distributed holds');
  if ((mode === 'hot' || (mode === 'mixed' && mixedHold === 'hot')) && ids.length < hotSeats) fail('not enough hot seats');
  if (mode === 'overlap' && (ids.length < 3 || participants < 2)) fail('overlap needs at least 3 seats and 2 users');
  console.log(`mode=${mode} entry=${arrival ? 'arrival' : entry} performance=${performanceIds.join(',')} seats=${seats.length} available=${ids.length} pollUsers=${participants} holdUsers=${holdParticipants} mixedHold=${mode === 'mixed' ? mixedHold : 'n/a'} run=${runId}`);
  if (mode !== 'poll' && mode !== 'page') { holdAttempts.add(0); holdCompleted.add(0); }
  if (mode === 'queue') { queueAdmitted.add(0); queueReentries.add(0); }
  if (mode === 'replay') replayCompleted.add(0);
  if (mode === 'checkout') { checkoutCompleted.add(0); prepareCompleted.add(0); }
  if (mode === 'mixed') pollRequests.add(0);
  if (refreshCount && ['poll', 'page', 'mixed'].includes(mode)) refreshRequests.add(0);
  if (reloadCount) pageReloads.add(0);
  const startAt = startDelay ? Date.now() + startDelay * 1000 : null;
  if (startAt) console.log(`start scheduled=${new Date(startAt).toISOString()}`);
  // light 검증 기준: 준비 요청과 같은 인코딩 응답 길이. 좌석 상태 문자열 차이로 조금 달라질 수 있어 절반 이상이면 정상으로 본다.
  const seatBodyLength = Number(response.headers['Content-Length'] || 0);
  if (seatCheck === 'light' && !seatBodyLength) throw new Error('SEAT_CHECK=light needs a Content-Length on the seat response');
  // csv 계정은 모든 VU가 같이 쓰는 SharedArray에 있다. setup 반환값은 VU마다 복사되므로 목록을 싣지 않는다(#574).
  // 도착률 초당 450명이면 2만 명 넘는 토큰이 VU 2천여 개에 복사돼 부하 발생기 메모리가 바닥났다.
  if (mode === 'checkout') return { checkoutSeats, ...(setupMode === 'self' ? { users: activeUsers } : {}), startAt: null, seatBodyLength };
  // queue는 빈 좌석 ids만 사용한다. 전체 seatIds까지 VU마다 복사하지 않는다.
  if (mode === 'queue') return { ids, seatCount: seats.length, ...(setupMode === 'self' ? { users: activeUsers } : {}), startAt, seatBodyLength };
  return { ids, seatCount: seats.length, seatIds: seats.map(s => s.seatId), ...(setupMode === 'self' ? { users: activeUsers } : {}), startAt, seatBodyLength };
}
function run(data) {
  const activeUsers = setupMode === 'self' ? data.users : users;
  if (data.startAt) { const wait = data.startAt - Date.now(); if (wait > 0) sleep(wait / 1000); }
  const origin = data.startAt || exec.scenario.startTime;
  // 도착률 mixed: 반복 i번째 도착자가 선점자인지 고르게 섞어 정한다. 선점자 비율이 실행 내내 같다.
  const arrivalIndex = arrival ? exec.scenario.iterationInTest : -1;
  const totalArrivals = participants + holdParticipants;
  // constant-arrival-rate는 끝 경계에서 반복을 하나 더 시작할 수 있다. 계획 인원 밖 반복은 사용자가 없으니 요청 없이 끝낸다.
  if (arrival && arrivalIndex >= totalArrivals) { arrivalExtra.add(1); return; }
  const userBase = bases[exec.scenario.iterationInTest % bases.length];
  const holdOrdinal = arrival && mode === 'mixed' && Math.floor((arrivalIndex + 1) * holdParticipants / totalArrivals) > Math.floor(arrivalIndex * holdParticipants / totalArrivals)
    ? Math.floor(arrivalIndex * holdParticipants / totalArrivals) : -1;
  const pollUser = mode === 'poll' || mode === 'page' || (mode === 'mixed' && (arrival ? holdOrdinal < 0 : exec.vu.idInTest <= participants));
  if (pollUser) {
    return runPoll(data, { base: userBase, performanceId, users: activeUsers, entry, vus, participants, mode, headers, seatHeaders, encodingMatches, seatGzipResponses, seatEncodingErrors, pollRequests, pollErrors, count, pollLatency, availabilityRequests, availabilityErrors, availabilityLatency, pageEntryLatency, startOffset, entryEndOffset, origin, refreshCount, refreshInterval, refreshRequests, arrival, arrivalRate, arrivalLag, seatCheck, reloadCount, reloadInterval, pageReloads, pageReloadLatency });
  }
  if (mode === 'queue') {
    return runQueue(data, { base: userBase, performanceId, users: activeUsers, runId, origin, headers, seatHeaders, encodingMatches, count,
      arrival, arrivalRate, arrivalLag, seatCheck, holdAttemptsPerUser, queueCheckout, maxWaitMs: queueMaxWaitMs,
      metrics: { queueAdmitted, queueWait, queueAdmittedOffset, queuePolls, queueReentries },
      pageEntryLatency, holdAttempts, holdCompleted, holdLatency, checkoutLatency, prepareLatency });
  }
  if (mode === 'checkout') {
    return runCheckout(data, { base: userBase, users: activeUsers, runId, origin, headers, seatHeaders, encodingMatches, count, startOffset, arrival, arrivalRate, arrivalLag,
      pageEntry: checkoutPageEntry, pageEntryLatency, holdAttempts, holdCompleted, holdLatency, checkoutLatency, prepareLatency, journeyLatency,
      checkoutCompleted, prepareCompleted, seatCheck });
  }
  return runHold(data, { base: userBase, performanceId, users: activeUsers, mode, participants, holdParticipants, entry, origin, mixedHold, hotSeats, runId, headers, holdAttempts, holdCompleted, replayCompleted, holdErrors, count, holdLatency, startOffset, arrival, arrivalRate, arrivalLag, arrivalIndex, holdOrdinal });
}
function handleSummary(data) {
  const { setup_data: setupData, ...safeData } = data;
  // 요약에는 사용 계정 ID만 남긴다(토큰 제외). csv 계정은 setup에 싣지 않으므로 SharedArray에서 꺼낸다.
  const summaryUsers = setupMode === 'csv' ? Array.from(users) : (setupData && setupData.users);
  const safeSetup = setupData ? { ...setupData, ...(Array.isArray(summaryUsers) ? { users: summaryUsers.map(user => ({ id: user.id })) } : {}) } : setupData;
  const report = { ...safeData, setup_data: safeSetup, conditions: { mode, seatCheck, usersSource: setupData && Array.isArray(setupData.users) ? 'setup' : 'shared', entry: arrival ? 'arrival' : entry, arrivalRate: arrival ? arrivalRate : null, arrivalSeconds: arrival ? arrivalSeconds : null,
    mixedHold: mode === 'mixed' ? mixedHold : null, performanceId, performanceIds: mode === 'checkout' ? performanceIds : null, participants, holdParticipants,
    vus: mode === 'mixed' ? totalUsers : vus, refreshCount, refreshIntervalSeconds: refreshCount ? refreshInterval : null, reloadCount, reloadIntervalSeconds: reloadCount ? reloadInterval : null,
    maxDuration: __ENV.MAX_DURATION || '5m',
    hotSeats, startDelaySeconds: startDelay || null, checkoutPageEntry: mode === 'checkout' ? checkoutPageEntry : null, holdAttempts: mode === 'queue' ? holdAttemptsPerUser : null, queueCheckout: mode === 'queue' ? queueCheckout : null, seatEncoding, runId, baseUrl: base, baseUrls: bases.length > 1 ? bases : null, rowOffset } };
  const out = { stdout: JSON.stringify(report, null, 2) };
  if (__ENV.SUMMARY_PATH) out[__ENV.SUMMARY_PATH] = JSON.stringify(report, null, 2);
  return out;
}

return { options, setup, run, handleSummary };
}
