export type PendingReservation = { key: string; seatIds: number[] };

function storageKey(memberId: number, performanceId: number) {
  return `fanq.ticketReservation.${memberId}.${performanceId}`;
}

export function loadPendingReservation(memberId: number, performanceId: number): PendingReservation | null {
  try {
    const value = JSON.parse(sessionStorage.getItem(storageKey(memberId, performanceId)) ?? 'null');
    if (!value || typeof value.key !== 'string' || !value.key.trim() || value.key.length > 100
      || !Array.isArray(value.seatIds) || value.seatIds.length === 0
      || value.seatIds.some((id: unknown) => !Number.isSafeInteger(id) || Number(id) <= 0)
      || new Set(value.seatIds).size !== value.seatIds.length) return null;
    return { key: value.key, seatIds: value.seatIds };
  } catch { return null; }
}

export function savePendingReservation(memberId: number, performanceId: number, request: PendingReservation): boolean {
  try { sessionStorage.setItem(storageKey(memberId, performanceId), JSON.stringify(request)); return true; }
  catch { return false; }
}

export function clearPendingReservation(memberId: number, performanceId: number) {
  try { sessionStorage.removeItem(storageKey(memberId, performanceId)); } catch { /* 저장소를 사용할 수 없음 */ }
}
