import http from 'k6/http';
import { sleep } from 'k6';

// 한 좌석 선택의 모든 전송은 동일한 키와 본문을 사용한다. 로그에는 인증 토큰을 남기지 않는다.
export function reserveWithRetry({ base, userId, performanceId, seatIds, key, requestHeaders }) {
  const body = JSON.stringify({ performanceId, seatIds });
  const maxRetries = 5;
  let response;
  for (let attempt = 0; attempt <= maxRetries; attempt++) {
    const startedAt = new Date().toISOString();
    response = http.post(`${base}/api/ticket-reservations`, body,
      { headers: requestHeaders, tags: { name: 'POST reservation' } });
    let result = {}; try { result = response.json() || {}; } catch (_) { /* ALB HTML or empty response */ }
    const retryable = response.status === 0 || response.status === 502 || response.status === 503;
    console.log(JSON.stringify({ event: 'ticket_reservation_attempt', userId, performanceId, seatIds, key,
      attempt: attempt + 1, startedAt, status: response.status, code: result.code || null,
      reservationId: result.reservationId || null, retry: retryable && attempt < maxRetries }));
    if (!retryable || attempt === maxRetries) return response;
    const header = response.headers['Retry-After'];
    const seconds = Number(header);
    const dateDelay = header && !Number.isFinite(seconds) ? Date.parse(header) - Date.now() : NaN;
    const serverDelay = header && Number.isFinite(seconds) && seconds >= 0 ? seconds * 1000 : Number.isFinite(dateDelay) ? Math.max(0, dateDelay) : 0;
    const delay = Math.max(serverDelay, Math.min(8000, 1000 * 2 ** attempt));
    sleep((delay + Math.random() * Math.min(1000, delay * 0.2)) / 1000);
  }
  return response;
}
