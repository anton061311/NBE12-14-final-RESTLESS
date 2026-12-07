"use client";

/**
 * 이벤트 오픈 시각 입력. 날짜를 고르고 30분 단위 시각을 목록에서 고른다(#706). 사람이 입력하는 오픈 시각은 이 화면에서 00분, 30분으로 맞춘다.
 * 백엔드는 드롭 주최자 등록만 같은 규칙을 검사한다.
 * 값은 datetime-local과 같은 "YYYY-MM-DDTHH:mm" 문자열이라 기존 폼 상태를 그대로 쓴다.
 * from, to("HH:mm")로 고를 수 있는 시각을 좁힌다. 기존 값이 30분 단위가 아니면 목록에 그 값도 남겨 화면이 깨지지 않게 한다.
 */
export const SLOT_MINUTES = 30;

const pad = (n: number) => String(n).padStart(2, "0");

const slotTimes = (from: string, to: string) => {
  const toMin = (s: string) => Number(s.slice(0, 2)) * 60 + Number(s.slice(3, 5));
  const out: string[] = [];
  for (let m = toMin(from); m <= toMin(to); m += SLOT_MINUTES) out.push(`${pad(Math.floor(m / 60))}:${pad(m % 60)}`);
  return out;
};

export function SlotPicker({
  id,
  value,
  onChange,
  disabled,
  required,
  from = "00:00",
  to = "23:30",
  label,
  invalid,
  describedBy,
}: {
  id: string;
  value: string;
  onChange: (v: string) => void;
  disabled?: boolean;
  required?: boolean;
  from?: string;
  to?: string;
  label?: string;
  invalid?: boolean;
  describedBy?: string;
}) {
  const date = value.slice(0, 10);
  const time = value.slice(11, 16);
  const times = slotTimes(from, to);
  const options = time && !times.includes(time) ? [...times, time].sort() : times;
  const name = label ?? "오픈";

  return (
    <div className="fq-slot">
      <input
        id={id}
        className="fq-input"
        type="date"
        aria-label={`${name} 날짜`}
        aria-invalid={invalid}
        aria-describedby={describedBy}
        disabled={disabled}
        required={required}
        value={date}
        onChange={(e) => onChange(e.target.value ? `${e.target.value}T${time || times[0]}` : "")}
      />
      <select
        className="fq-input"
        aria-label={`${name} 시각`}
        aria-invalid={invalid}
        aria-describedby={describedBy}
        disabled={disabled || !date}
        required={required}
        value={time}
        onChange={(e) => onChange(`${date}T${e.target.value}`)}
      >
        {time ? null : <option value="">시각</option>}
        {options.map((t) => (
          <option key={t} value={t} disabled={!times.includes(t)}>
            {t}
          </option>
        ))}
      </select>
    </div>
  );
}
