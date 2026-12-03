/** 운영 화면 폼 공용 도구. datetime-local 입력은 브라우저 시간대 기준 "YYYY-MM-DDTHH:mm" 문자열이다 */

/** 지금부터 ms 뒤를 분 단위로 자른 datetime-local 값 */
export const local = (ms: number) => {
  const d = new Date(Date.now() + ms);
  d.setSeconds(0, 0);
  return toLocal(d.getTime());
};
/** 지금부터 ms 뒤 이후의 가장 가까운 00분이나 30분. 오픈 시각 기본값에 쓴다(#706) */
export const nextSlot = (ms: number) => {
  const d = new Date(Date.now() + ms);
  d.setSeconds(0, 0);
  const add = (30 - (d.getMinutes() % 30)) % 30;
  d.setMinutes(d.getMinutes() + add);
  return toLocal(d.getTime());
};
export const iso = (v: string) => new Date(v).toISOString();
export const toLocal = (t: number) => new Date(t - new Date(t).getTimezoneOffset() * 60000).toISOString().slice(0, 16);
/** ISO 문자열을 datetime-local 값으로. 없으면 빈 문자열 */
export const isoToLocal = (v: string | null | undefined) => (v ? toLocal(new Date(v).getTime()) : "");
export const fmt = (t: number) =>
  new Date(t).toLocaleString("ko-KR", { month: "long", day: "numeric", weekday: "short", hour: "2-digit", minute: "2-digit" });

/** 백엔드 검증 오류(details.fields)의 첫 메시지. 없으면 null */
export const firstFieldError = (details: Record<string, unknown> | null) => {
  const fields = details?.fields as Record<string, string> | undefined;
  return fields ? Object.values(fields)[0] ?? null : null;
};

/**
 * 이미지 주소 검사. 백엔드 ImageUrlValidator와 같은 규칙이다.
 * 비우면 이미지 없음으로 저장하고, 쓰면 500자 이하의 https:// 주소나 /로 시작하는 사이트 안 경로만 받는다.
 */
export function imageUrlError(v: string): string | null {
  const s = v.trim();
  if (!s) return null;
  if (s.length > 500) return "이미지 주소는 500자 이하로 입력해 주세요.";
  if (/[\s\\]/.test(s)) return "이미지 주소에 공백이나 역슬래시를 넣을 수 없어요.";
  if (s.startsWith("/") && !s.startsWith("//")) return null;
  // 서버처럼 호스트가 있어야 하고, 사용자 정보(user@)는 받지 않는다
  const host = /^https:\/\//i.test(s) ? s.slice(8).split(/[/?#]/)[0] : "";
  if (host && !host.includes("@")) return null;
  return "https://로 시작하는 주소나 /로 시작하는 경로를 입력해 주세요.";
}
/** 요청에 넣을 이미지 주소. 비어 있으면 null */
export const imageUrlBody = (v: string) => v.trim() || null;
