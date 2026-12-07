import http from 'k6/http';
import exec from 'k6/execution';
import { sleep } from 'k6';
import { reserveWithRetry } from './reservation-retry.js';

function json(res) { try { return res.json(); } catch (_) { return null; } }

/**
 * 대기열을 거쳐 예매하는 사용자 한 명 (ADR-0010). 서버에서 대기열을 켜야 한다(restless.ticketing.queue.enabled=true).
 * 진입 → 응답의 pollAfterMs마다 순번 조회 → 입장권 → 입장권을 붙여 좌석 화면 → 선점(실패하면 다른 좌석으로 HOLD_ATTEMPTS번까지)
 * → QUEUE_CHECKOUT=1이면 checkout과 결제 준비. 결제 승인은 보내지 않는다.
 */
export function enterAndWait(base, performanceId, headers, user, maxWaitMs, metrics) {
  const started = Date.now();
  const enter = () => http.post(`${base}/api/performances/${performanceId}/queue`, null,
    { headers: headers(user), tags: { name: 'POST queue entry' } });
  let res = enter();
  let body = res.status === 200 ? json(res) : null;
  let polls = 0;
  while (body && body.status === 'WAITING') {
    if (Date.now() - started > maxWaitMs) return { outcome: 'queue_timeout', polls, waited: Date.now() - started };
    sleep(Math.max(0.05, Number(body.pollAfterMs || 1000) / 1000));
    res = http.get(`${base}/api/performances/${performanceId}/queue/status`,
      { headers: { ...headers(user), 'Queue-Ticket': body.ticket }, tags: { name: 'GET queue status' } });
    polls++;
    const code = (json(res) || {}).code;
    if (res.status === 409 && code === 'TICKET_QUEUE_REENTRY_REQUIRED') {
      if (metrics) metrics.queueReentries.add(1);
      res = enter();
    }
    body = res.status === 200 ? json(res) : null;
  }
  if (!body || body.status !== 'ADMITTED' || typeof body.pass !== 'string') {
    return { outcome: `queue_${res.status}_${(json(res) || {}).code || 'error'}`, polls, waited: Date.now() - started };
  }
  return { outcome: 'admitted', pass: body.pass, polls, waited: Date.now() - started };
}

export function runQueue(data, context) {
  const { base, performanceId, users, runId, origin, headers, seatHeaders, encodingMatches, count, arrival, arrivalRate, arrivalLag,
    seatCheck, holdAttemptsPerUser, queueCheckout, maxWaitMs, metrics, pageEntryLatency, holdAttempts, holdCompleted, holdLatency,
    checkoutLatency, prepareLatency } = context;
  const n = exec.scenario.iterationInTest;
  const user = users[n];
  if (arrival) arrivalLag.add(Math.max(0, Date.now() - (exec.scenario.startTime + n * 1000 / arrivalRate)));

  const queued = enterAndWait(base, performanceId, headers, user, maxWaitMs, metrics);
  metrics.queuePolls.add(queued.polls);
  if (queued.outcome !== 'admitted') { count(queued.outcome, true); return; }
  metrics.queueAdmitted.add(1);
  metrics.queueWait.add(queued.waited);
  metrics.queueAdmittedOffset.add(Date.now() - origin);
  const withPass = (h) => ({ ...h, 'Queue-Pass': queued.pass });

  // 좌석 화면: 입장권을 붙여 좌석과 구매 가능 정보를 함께 받는다.
  const light = seatCheck === 'light';
  const pageStart = Date.now();
  const [seats, availability] = http.batch([
    ['GET', `${base}/api/performances/${performanceId}/seats`, null,
      { headers: withPass(seatHeaders(user)), tags: { name: 'GET seats', phase: 'entry' }, ...(light ? { responseType: 'none' } : {}) }],
    ['GET', `${base}/api/performances/${performanceId}/booking-availability`, null,
      { headers: withPass(headers(user)), tags: { name: 'GET booking availability', phase: 'entry' } }],
  ]);
  const pageElapsed = Date.now() - pageStart;
  const seatList = light ? null : (seats.status === 200 ? json(seats) : null);
  const seatsOk = seats.status === 200 && encodingMatches(seats) && (light
    ? Number(seats.headers['Content-Length'] || 0) * 2 >= data.seatBodyLength
    : Array.isArray(seatList) && seatList.length === data.seatCount);
  const availabilityOk = availability.status === 200 && Number.isInteger((json(availability) || {}).remaining);
  pageEntryLatency.add(pageElapsed, { outcome: seatsOk && availabilityOk ? 'ok' : 'error' });
  if (!seatsOk || !availabilityOk) {
    count(seats.status === 403 || availability.status === 403 ? 'page_pass_rejected' : 'page_error', true);
    return;
  }

  // 선점: 사용자마다 다른 좌석부터 시작해 실패하면 다음 좌석을 고른다. 좌석이 다 잡힌 뒤의 실패는 정상 결과다.
  const ids = data.ids;
  let reservationId = null;
  for (let attempt = 0; attempt < holdAttemptsPerUser && !reservationId; attempt++) {
    if (!ids.length) break;
    const seatId = ids[(n + attempt * 7919) % ids.length];
    holdAttempts.add(1);
    const key = `perf-${runId}-${user.id}-${attempt}`;
    const hold = reserveWithRetry({ base, userId: user.id, performanceId, seatIds: [seatId], key,
      requestHeaders: withPass(headers(user, key)) });
    holdCompleted.add(1);
    const code = (json(hold) || {}).code;
    if (hold.status === 201) {
      reservationId = (json(hold) || {}).reservationId;
      holdLatency.add(hold.timings.duration, { outcome: 'created' });
    } else if (hold.status === 409 && (code === 'SEAT_UNAVAILABLE' || code === 'SEAT_LOCK_TIMEOUT')) {
      holdLatency.add(hold.timings.duration, { outcome: code === 'SEAT_UNAVAILABLE' ? 'unavailable' : 'lock_timeout' });
    } else {
      holdLatency.add(hold.timings.duration, { outcome: 'error' });
      count(`hold_${hold.status}_${code || 'error'}`, true);
      return;
    }
  }
  if (!reservationId) { count('hold_unavailable', false); return; }
  if (!queueCheckout) { count('created', false); return; }

  const checkout = http.post(`${base}/api/ticket-reservations/${reservationId}/checkout`, null,
    { headers: headers(user), tags: { name: 'POST checkout' } });
  const order = checkout.status === 200 ? json(checkout) : null;
  checkoutLatency.add(checkout.timings.duration, { outcome: order ? 'ok' : 'error' });
  if (!order) { count(`checkout_${(json(checkout) || {}).code || checkout.status}`, true); return; }
  const prepare = http.post(`${base}/api/payments`, JSON.stringify({ payableType: 'TICKET', payableId: reservationId }),
    { headers: headers(user, `perf-${runId}-${user.id}-pay`), tags: { name: 'POST payment prepare' } });
  const payment = prepare.status === 201 ? json(prepare) : null;
  const prepared = !!payment && payment.status === 'READY' && payment.amount === order.totalAmount;
  prepareLatency.add(prepare.timings.duration, { outcome: prepared ? 'ok' : 'error' });
  count(prepared ? 'prepared' : `prepare_${(json(prepare) || {}).code || prepare.status}`, !prepared);
}
