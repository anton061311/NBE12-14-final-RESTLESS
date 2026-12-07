"use client";

/** 목록에 지난 이벤트를 함께 보여 줄지 고르는 체크박스. 기본은 꺼져 있다 */
export default function PastToggle({ checked, onChange, count }: { checked: boolean; onChange: (v: boolean) => void; count?: number }) {
  return (
    <label className="fq-past-toggle">
      <input type="checkbox" checked={checked} onChange={(e) => onChange(e.target.checked)} />
      지난 이벤트도 보기
      {count !== undefined ? <small>{count}</small> : null}
    </label>
  );
}
