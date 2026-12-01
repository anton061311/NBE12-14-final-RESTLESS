export type QueuePass = { pass: string; passExpiresAt: string };
export type Waiting = { status: "WAITING"; ticket: string; number: number; ahead: number; admitAt: string; pollAfterMs: number; receivedAt: number };

export function validPass(value: QueuePass | null, now: number): value is QueuePass {
  return !!value && typeof value.pass === "string" && value.pass.length > 0 && Number.isFinite(Date.parse(value.passExpiresAt)) && Date.parse(value.passExpiresAt) > now;
}

// 서버가 알려준 차례 시각까지 앞 인원이 고르게 줄어드는 근사치다.
export function estimatedAhead(waiting: Waiting, now: number): number {
  const duration = Date.parse(waiting.admitAt) - waiting.receivedAt;
  if (!Number.isFinite(duration) || duration <= 0) return 0;
  return Math.max(0, Math.min(waiting.ahead, Math.ceil(waiting.ahead * (Date.parse(waiting.admitAt) - now) / duration)));
}
