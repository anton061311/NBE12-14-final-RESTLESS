"use client";

import { useEffect, useState } from "react";
import type { ReactNode } from "react";
import { useToast } from "@/components/Toast";
import { ApiError, api } from "@/lib/api";
import { useLoad } from "@/lib/hooks";
import type { OrganizerConcert, OrganizerVenue, TicketSeatInfo } from "@/lib/types";
import { firstFieldError, imageUrlBody, imageUrlError, iso, toLocal } from "../form-utils";
import { SlotPicker } from "../slot-picker";
import { isRadialLayout, mapBounds, radialLayoutCenter, sectionLabelPosition, sectionOutline } from "../../performances/seat-map";

const day = (offset: number) => new Date(Date.now() + offset * 86400_000).toLocaleDateString("sv-SE");
const tomorrowEvening = () => {
  const d = new Date(Date.now() + 86400_000);
  d.setHours(20, 0, 0, 0);
  return toLocal(d.getTime());
};

export function CreateConcert({ onCreated, children }: { onCreated: (id: number) => void; children?: ReactNode }) {
  const toast = useToast();
  const { data: venues, loading: venuesLoading, error: venuesError } = useLoad(() => api<OrganizerVenue[]>("/api/organizer/venues"));
  const selectableVenues = venues?.filter((venue) => venue.layouts.some((layout) => layout.status !== "ARCHIVED"));
  const [f, setF] = useState({ venueId: 0, layoutId: 0, title: "", description: "", periodStartDate: day(14), periodEndDate: day(15), durationMinutes: 120, bookingOpensAt: tomorrowEvening(), imageUrl: "" });
  const selectedVenue = venues?.find((venue) => venue.venueId === f.venueId) ?? null;
  const availableLayouts = selectedVenue?.layouts.filter((layout) => layout.status !== "ARCHIVED") ?? [];
  useEffect(() => {
    if (f.venueId === 0 && selectableVenues?.length) setF((current) => ({ ...current, venueId: selectableVenues[0].venueId, layoutId: selectableVenues[0].layouts.find((layout) => layout.status !== "ARCHIVED")?.layoutId ?? 0 }));
  }, [f.venueId, venues]);
  const [error, setError] = useState<string | null>(null);
  const [saving, setSaving] = useState(false);

  const submit = async (e: React.FormEvent) => {
    e.preventDefault();
    if (!f.title.trim()) return setError("공연 제목을 입력해 주세요.");
    const img = imageUrlError(f.imageUrl);
    if (img) return setError(img);
    if (!f.venueId || !f.layoutId) return setError("공연장과 좌석 배치를 선택해 주세요.");
    if ((f.periodStartDate === "") !== (f.periodEndDate === "")) return setError("공연 기간은 시작일과 종료일을 함께 정해 주세요.");
    if (f.periodStartDate && f.periodStartDate > f.periodEndDate) return setError("공연 종료일은 시작일과 같거나 뒤여야 해요.");
    setError(null);
    setSaving(true);
    try {
      const r = await api<OrganizerConcert>("/api/organizer/concerts", {
        method: "POST",
        body: {
          venueId: f.venueId,
          layoutId: f.layoutId,
          title: f.title.trim(),
          description: f.description || null,
          periodStartDate: f.periodStartDate || null,
          periodEndDate: f.periodEndDate || null,
          durationMinutes: f.durationMinutes || null,
          bookingOpensAt: f.bookingOpensAt ? iso(f.bookingOpensAt) : null,
          imageUrl: imageUrlBody(f.imageUrl),
        },
      });
      toast(`공연 #${r.concertId}을 만들었어요`, "ok");
      onCreated(r.concertId);
    } catch (err) {
      const ex = err as ApiError;
      setError(firstFieldError(ex.details) ?? ex.message);
    } finally {
      setSaving(false);
    }
  };

  return (
    <form className="fq-card is-pad fq-form fq-admin fq-concert-manage" onSubmit={submit} noValidate>
      <div className="fq-between"><span className="fq-eyebrow">새 공연</span></div>
      <h2 style={{ marginTop: 8 }}>공연 만들기</h2>
      <div className="fq-concert-manage-sections">
      <section className="fq-concert-manage-section fq-form"><span className="fq-eyebrow">공연 정보</span>
      <div className="fq-field">
        <label htmlFor="c-title">공연 제목</label>
        <input id="c-title" className="fq-input" maxLength={200} value={f.title} onChange={(e) => setF({ ...f, title: e.target.value })} placeholder="NOVA 월드투어 서울" />
      </div>
      <div className="fq-field">
        <label htmlFor="c-img">포스터 이미지 주소 (선택)</label>
        <p className="fq-hint">https:// 주소나 /posters/a.jpg 같은 사이트 경로. 비우면 그래픽 포스터가 나와요</p>
        <input id="c-img" className="fq-input" maxLength={500} value={f.imageUrl} onChange={(e) => setF({ ...f, imageUrl: e.target.value })} placeholder="https://" />
      </div>
      <div className="fq-field">
        <label htmlFor="c-desc">소개</label>
        <textarea id="c-desc" className="fq-input" maxLength={5000} value={f.description} onChange={(e) => setF({ ...f, description: e.target.value })} />
      </div>
      </section>
      <section className="fq-concert-manage-section fq-form">
        <span className="fq-eyebrow">공연장과 좌석 배치</span>
      <div className="fq-form-2">
        <div className="fq-field">
          <label htmlFor="c-venue">공연장</label>
          {venuesError ? <p className="fq-err" role="alert">공연장 목록을 불러오지 못했어요. {venuesError.message}</p> : null}
          <select id="c-venue" className="fq-input" value={f.venueId || ""} disabled={venuesLoading || !venues?.length} onChange={(e) => {
            const venueId = Number(e.target.value);
            const venue = venues?.find((item) => item.venueId === venueId);
            setF({ ...f, venueId, layoutId: venue?.layouts.find((layout) => layout.status !== "ARCHIVED")?.layoutId ?? 0 });
          }}>
            <option value="" disabled>{venuesLoading ? "공연장 불러오는 중…" : "공연장을 선택해 주세요"}</option>
            {selectableVenues?.map((venue) => <option key={venue.venueId} value={venue.venueId}>{venue.name} · {venue.address}</option>)}
          </select>
          {selectedVenue ? <p className="fq-hint">공연장 #{selectedVenue.venueId} · {selectedVenue.address}</p> : null}
        </div>
        <div className="fq-field">
          <label htmlFor="c-layout">좌석 배치</label>
          <select id="c-layout" className="fq-input" value={f.layoutId || ""} disabled={!selectedVenue || availableLayouts.length === 0} onChange={(e) => setF({ ...f, layoutId: Number(e.target.value) })}>
            <option value="" disabled>좌석 배치를 선택해 주세요</option>
            {availableLayouts.map((layout) => <option key={layout.layoutId} value={layout.layoutId}>{layout.name} · {layout.sellableSeats.toLocaleString()}석 · {layout.status}</option>)}
          </select>
          {selectedVenue && availableLayouts.length === 0 ? <p className="fq-hint">선택한 공연장에 등록된 좌석 배치가 없어요.</p> : null}
        </div>
      </div>
      {f.venueId && f.layoutId ? <LayoutPreview key={`${f.venueId}-${f.layoutId}`} venueId={f.venueId} layoutId={f.layoutId} layoutName={availableLayouts.find((layout) => layout.layoutId === f.layoutId)?.name ?? ""} /> : null}
      </section>
      <section className="fq-concert-manage-section fq-form"><span className="fq-eyebrow">일정과 예매</span>
      <div className="fq-form-2" style={{ gridTemplateColumns: "repeat(auto-fit, minmax(160px, 1fr))" }}>
        <div className="fq-field">
          <label htmlFor="c-start">공연 시작일</label>
          <input id="c-start" className="fq-input" type="date" value={f.periodStartDate} onChange={(e) => setF({ ...f, periodStartDate: e.target.value })} />
        </div>
        <div className="fq-field">
          <label htmlFor="c-end">공연 종료일</label>
          <input id="c-end" className="fq-input" type="date" value={f.periodEndDate} onChange={(e) => setF({ ...f, periodEndDate: e.target.value })} />
        </div>
        <div className="fq-field">
          <label htmlFor="c-dur">공연 시간 (분)</label>
          <input id="c-dur" className="fq-input" type="number" min={1} value={f.durationMinutes} onChange={(e) => setF({ ...f, durationMinutes: Number(e.target.value) })} />
        </div>
      </div>
      <div className="fq-field">
        <label htmlFor="c-opens">예매 오픈</label>
        <p className="fq-hint">모든 회차의 예매가 이 시각에 열려요. 비워 두면 상세 화면에서 정해요</p>
        <SlotPicker id="c-opens" label="예매 오픈" value={f.bookingOpensAt} onChange={(value) => setF({ ...f, bookingOpensAt: value })} />
      </div>
      {error ? (
        <p className="fq-err" role="alert">
          {error}
        </p>
      ) : null}
      </section>
      {children}
      </div>
      <div className="fq-row"><button className="fq-btn is-grad" disabled={saving}>
        {saving ? "만드는 중…" : "공연 만들기"}
      </button></div>
    </form>
  );
}

export function sectionColorFor(label: string, labels: string[]) {
  const orderedLabels = [...labels].sort((a, b) => a.localeCompare(b, "ko", { numeric: true }));
  const index = orderedLabels.indexOf(label);
  return `hsl(${((index < 0 ? 0 : index) * 137.5) % 360} 58% 62%)`;
}

type PreviewSeat = { venueSeatId: number; sectionLabel: string; rowLabel: string; seatNumber: string; posX: number; posY: number };

export function LayoutPreview({ venueId, layoutId, layoutName, onSectionSelect }: { venueId: number; layoutId: number; layoutName: string; onSectionSelect?: (label: string | null) => void }) {
  const { data, loading, error, reload } = useLoad(() => api<PreviewSeat[]>(`/api/organizer/venues/${venueId}/layouts/${layoutId}/seats`));
  const [focusedSection, setFocusedSection] = useState<string | null>(null);
  if (loading) return <p className="fq-hint">좌석 배치를 불러오는 중이에요…</p>;
  if (error) return <div className="fq-err" role="alert">좌석 배치를 불러오지 못했어요. <button type="button" className="fq-btn is-ghost is-sm" onClick={() => { void reload().catch(() => undefined); }}>다시 불러오기</button></div>;
  if (!data?.length) return <p className="fq-hint">미리 볼 수 있는 판매 좌석이 없어요.</p>;
  const sectionLabels = [...new Set(data.map((seat) => seat.sectionLabel))].sort((a, b) => a.localeCompare(b, "ko", { numeric: true }));
  const isOlympicHallSample = data.length === 100 && sectionLabels.length === 3 && layoutName.includes("반원형");
  const olympicCenters = [150, 90, 30];
  const olympicSeatsPerRow = new Map(sectionLabels.map((label) => [label, new Set(data.filter((seat) => seat.sectionLabel === label).map((seat) => seat.seatNumber)).size]));
  const mapSeats: TicketSeatInfo[] = data.map((seat) => {
    if (!isOlympicHallSample) return { ...seat, seatId: seat.venueSeatId, grade: "", price: 0, status: "AVAILABLE" };
    const sectionIndex = sectionLabels.indexOf(seat.sectionLabel);
    const count = olympicSeatsPerRow.get(seat.sectionLabel) ?? 1;
    const center = olympicCenters[sectionIndex] ?? 90;
    const angle = (center + ((count + 1) / 2 - Number(seat.seatNumber)) * 8) * Math.PI / 180;
    const radius = 185 + (Number(seat.rowLabel) - 1) * 40;
    return { ...seat, seatId: seat.venueSeatId, posX: 450 + radius * Math.cos(angle), posY: 80 + radius * Math.sin(angle), grade: "", price: 0, status: "AVAILABLE" };
  });
  const radialLayout = isRadialLayout(mapSeats);
  const radialCenter = isOlympicHallSample ? { x: 450, y: 80 } : radialLayout ? radialLayoutCenter(mapSeats) : null;
  const circularLayout = radialLayout && mapSeats.length >= 9000;
  const radialZoomPositions = radialLayout && radialCenter ? (() => {
    const rowAngles = new Map<string, number[]>();
    for (const seat of mapSeats) {
      const angle = Math.atan2(Number(seat.posY) - radialCenter.y, Number(seat.posX) - radialCenter.x);
      const key = `${seat.sectionLabel}/${seat.rowLabel}`;
      rowAngles.set(key, [...(rowAngles.get(key) ?? []), angle]);
    }
    const rowCenters = new Map([...rowAngles].map(([key, angles]) => [key, Math.atan2(
      angles.reduce((sum, angle) => sum + Math.sin(angle), 0),
      angles.reduce((sum, angle) => sum + Math.cos(angle), 0),
    )]));
    const innerRadius = Math.min(...mapSeats.map((seat) => Math.hypot(
      Number(seat.posX) - radialCenter.x, Number(seat.posY) - radialCenter.y,
    )));
    return new Map(mapSeats.map((seat) => {
      const x = Number(seat.posX) - radialCenter.x;
      const y = Number(seat.posY) - radialCenter.y;
      const radius = Math.hypot(x, y);
      const angle = Math.atan2(y, x);
      if (circularLayout) return [seat.seatId, { posX: x * 7.5, posY: y * 7.5 }];
      const centerAngle = rowCenters.get(`${seat.sectionLabel}/${seat.rowLabel}`) ?? angle;
      const offset = Math.atan2(Math.sin(angle - centerAngle), Math.cos(angle - centerAngle));
      const scaledRadius = innerRadius * 12 + (radius - innerRadius) * 9;
      const scaledAngle = centerAngle + offset * (radius * 12 / scaledRadius);
      return [seat.seatId, { posX: scaledRadius * Math.cos(scaledAngle), posY: scaledRadius * Math.sin(scaledAngle) }];
    }));
  })() : null;
  const sections = sectionLabels.map((label) => {
    const items = mapSeats.filter((seat) => seat.sectionLabel === label);
    const sectionIndex = sectionLabels.indexOf(label);
    const displayName = `${sectionIndex + 1}구역`;
    return { label, displayName, items,
      outline: sectionOutline(items, false, radialCenter),
      labelPosition: sectionLabelPosition(items, false, radialCenter) };
  });
  const activeSection = sections.find((section) => section.label === focusedSection) ?? null;
  const displayRadialCenter = activeSection && radialLayout ? { x: 0, y: 0 } : radialCenter;
  const focusOutlineCenter = isOlympicHallSample ? { x: 450, y: 80 } : displayRadialCenter;
  const compactFocusedOutline = activeSection !== null && data.length === 1000;
  const kspoFocusedOutline = activeSection !== null && data.length === 500 && layoutName.includes("500석");
  const displaySeats = activeSection?.items.map((seat) => ({
    ...seat,
    ...(radialZoomPositions?.get(seat.seatId) ?? {}),
  })) ?? [];
  const seatPitch = (items: TicketSeatInfo[]) => {
    let pitch = Infinity;
    const rows = new Map<string, number[]>();
    for (const seat of items) {
      const key = `${seat.sectionLabel}/${seat.rowLabel}`;
      rows.set(key, [...(rows.get(key) ?? []), Number(seat.posX)]);
    }
    for (const row of rows.values()) {
      const positions = [...new Set(row)].sort((a, b) => a - b);
      for (let i = 1; i < positions.length; i++) pitch = Math.min(pitch, positions[i] - positions[i - 1]);
    }
    const rowYs = new Map<string, number>();
    for (const seat of items) rowYs.set(`${seat.sectionLabel}/${seat.rowLabel}`, Number(seat.posY));
    const sortedRows = [...rowYs.values()].sort((a, b) => a - b);
    for (let i = 1; i < sortedRows.length; i++) pitch = Math.min(pitch, sortedRows[i] - sortedRows[i - 1]);
    return pitch;
  };
  const pitch = activeSection ? seatPitch(displaySeats) : seatPitch(mapSeats);
  const seatSize = activeSection && radialLayout ? circularLayout ? 24 : 20 : Math.max(3, Math.min(10, Number.isFinite(pitch) ? pitch * 0.62 : 6));
  const innermostRow = circularLayout ? Math.min(...mapSeats.map((seat) => Number(seat.rowLabel))) : null;
  const sizeForSeat = (seat: TicketSeatInfo) => activeSection && circularLayout && Number(seat.rowLabel) !== innermostRow ? 32 : isOlympicHallSample && activeSection ? 16 : seatSize;
  const pointPadding = isOlympicHallSample ? 64 : activeSection ? Math.max(32, seatSize * 5) : radialLayout ? 24 : 36;
  const mapBoundsSeats = activeSection ? displaySeats : mapSeats;
  const baseBounds = mapBounds(mapSeats, pointPadding);
  const isCenterStage = layoutName === "원형 중앙 무대 10000석 가상 배치";
  const isFrontStage = layoutName === "직사각형 전면 무대 1000석 가상 배치";
  const padding = Math.max(baseBounds.width, baseBounds.height) * (isFrontStage ? 0.1 : 0.08) || 1;
  const stageDepth = Math.max(baseBounds.width, baseBounds.height) * (isCenterStage ? 0.045 : 0.06);
  const markerSize = isOlympicHallSample ? activeSection ? 16 : 10 : seatSize;
  const stageY = isCenterStage ? baseBounds.y + baseBounds.height / 2 - stageDepth / 2 : baseBounds.y - padding - stageDepth * 0.7;
  const stageX = isCenterStage ? baseBounds.x + baseBounds.width / 2 - baseBounds.width * 0.09 : baseBounds.x + baseBounds.width * 0.08;
  const stageWidth = isCenterStage ? baseBounds.width * 0.18 : baseBounds.width * 0.84;
  const rawBounds = mapBounds(mapBoundsSeats, pointPadding);
  const selectSection = (label: string | null) => {
    setFocusedSection(label);
    onSectionSelect?.(label);
  };
  const rows = activeSection ? [...new Set(displaySeats.map((seat) => seat.rowLabel))].map((row) => {
    const rowSeats = displaySeats.filter((seat) => seat.rowLabel === row);
    if (radialLayout) {
      const seatSize = sizeForSeat(rowSeats[0]);
      const rowCenter = displayRadialCenter ?? { x: 0, y: 0 };
      const angles = rowSeats.map((seat) => Math.atan2(Number(seat.posY) - rowCenter.y, Number(seat.posX) - rowCenter.x));
      const middleAngle = Math.atan2(angles.reduce((sum, angle) => sum + Math.sin(angle), 0), angles.reduce((sum, angle) => sum + Math.cos(angle), 0));
      const endpoint = rowSeats.reduce((chosen, seat) => {
        const offset = Math.atan2(Math.sin(Math.atan2(Number(seat.posY) - rowCenter.y, Number(seat.posX) - rowCenter.x) - middleAngle), Math.cos(Math.atan2(Number(seat.posY) - rowCenter.y, Number(seat.posX) - rowCenter.x) - middleAngle));
        const chosenOffset = Math.atan2(Math.sin(Math.atan2(Number(chosen.posY) - rowCenter.y, Number(chosen.posX) - rowCenter.x) - middleAngle), Math.cos(Math.atan2(Number(chosen.posY) - rowCenter.y, Number(chosen.posX) - rowCenter.x) - middleAngle));
        return offset < chosenOffset ? seat : chosen;
      });
      const centerX = rowSeats.reduce((sum, seat) => sum + Number(seat.posX), 0) / rowSeats.length;
      const centerY = rowSeats.reduce((sum, seat) => sum + Number(seat.posY), 0) / rowSeats.length;
      const dx = Number(endpoint.posX) - centerX, dy = Number(endpoint.posY) - centerY;
      const length = Math.hypot(dx, dy) || 1;
      const distance = seatSize * 2 + 20;
      return { row, x: Number(endpoint.posX) + dx / length * distance, y: Number(endpoint.posY) + dy / length * distance, fontSize: circularLayout ? 14.4 : seatSize * 0.45, textAnchor: "middle" as const };
    }
    const first = rowSeats.reduce((a, b) => Number(a.posX) < Number(b.posX) ? a : b);
    if (isOlympicHallSample) {
      const angle = Math.atan2(Number(first.posY) - 80, Number(first.posX) - 450);
      const distance = markerSize / 2 + 12;
      return { row, x: Number(first.posX) - Math.sin(angle) * distance, y: Number(first.posY) + Math.cos(angle) * distance, fontSize: 7, textAnchor: "middle" as const };
    }
    return { row, x: Number(first.posX) - markerSize * 1.6, y: Number(first.posY), fontSize: 7, textAnchor: "end" as const };
  }) : [];
  const bounds = rows.length ? (() => {
    const left = Math.min(rawBounds.x, ...rows.map((row) => row.x - 16));
    const top = Math.min(rawBounds.y, ...rows.map((row) => row.y - 12));
    const right = Math.max(rawBounds.x + rawBounds.width, ...rows.map((row) => row.x + 16));
    const bottom = Math.max(rawBounds.y + rawBounds.height, ...rows.map((row) => row.y + 12));
    return { x: left, y: top, width: right - left, height: bottom - top };
  })() : rawBounds;
  const viewX = isOlympicHallSample && !activeSection ? bounds.x : isCenterStage && !activeSection ? bounds.x - padding : activeSection ? bounds.x : bounds.x - padding;
  const viewY = isOlympicHallSample && !activeSection ? bounds.y : isCenterStage && !activeSection ? bounds.y - padding : activeSection ? bounds.y : stageY - padding * 0.12;
  const viewWidth = isOlympicHallSample && !activeSection ? bounds.width : activeSection ? bounds.width : bounds.width + padding * 2;
  const viewHeight = isOlympicHallSample && !activeSection ? bounds.height : activeSection ? bounds.height : isCenterStage ? bounds.height + padding * 2 : maxYWithStage(bounds.height, padding, stageDepth);
  function maxYWithStage(seatHeight: number, pad: number, stage: number) { return seatHeight + pad * 2 + stage; }
  return (
    <div className="fq-field">
      <div className="fq-between" style={{ gap: 12 }}><span>좌석 배치 미리보기</span>{activeSection ? <button type="button" className="fq-btn is-ghost is-sm" onClick={() => selectSection(null)}>전체 구역 보기</button> : null}</div>
      <p className="fq-hint">{activeSection ? `${activeSection.displayName} 좌석을 확대해 보여요. 좌석 번호와 열을 확인할 수 있어요.` : "구역을 눌러 좌석과 열 번호를 확인해요."}</p>
      <svg role="group" aria-label="선택한 좌석 배치 미리보기" viewBox={`${viewX} ${viewY} ${viewWidth} ${viewHeight}`} style={{ width: "100%", height: "min(62vw, 560px)", minHeight: 360, borderRadius: 12, background: "rgba(128,128,128,0.08)" }}>
        {(isCenterStage || isFrontStage) && !activeSection && <g><defs><linearGradient id={`preview-stage-gradient-${venueId}-${layoutId}`} x1="0" y1="0" x2="1" y2="1"><stop offset="0%" stopColor="#9a79ff" /><stop offset="100%" stopColor="#6544d6" /></linearGradient></defs>{isFrontStage ? <path d={`M ${stageX} ${stageY} H ${stageX + stageWidth} V ${stageY + stageDepth * 0.48} Q ${stageX + stageWidth / 2} ${stageY + stageDepth * 1.18} ${stageX} ${stageY + stageDepth * 0.48} Z`} fill={`url(#preview-stage-gradient-${venueId}-${layoutId})`} /> : <rect x={stageX} y={stageY} width={stageWidth} height={stageDepth} rx={stageDepth * 0.45} fill={`url(#preview-stage-gradient-${venueId}-${layoutId})`} />}<text x={stageX + stageWidth / 2} y={stageY + stageDepth * 0.4} textAnchor="middle" dominantBaseline="middle" fontSize={stageDepth * 0.24} fill="white" letterSpacing={stageDepth * 0.04}>STAGE</text></g>}
        {sections.map((section) => activeSection && activeSection.label !== section.label ? null : <g key={section.label}>
          <path d={activeSection ? sectionOutline(displaySeats, false, focusOutlineCenter, true, compactFocusedOutline, kspoFocusedOutline, circularLayout ? 36 : 14, circularLayout ? 100 : 0.45) : section.outline} fill={sectionColorFor(section.label, sectionLabels)} fillOpacity={activeSection ? 0.14 : 0.3} stroke={sectionColorFor(section.label, sectionLabels)} strokeWidth={activeSection ? markerSize * 0.08 : Math.max(1, markerSize * 0.12)} role={activeSection ? undefined : "button"} tabIndex={activeSection ? undefined : 0} aria-label={activeSection ? undefined : `${section.displayName} 확대`} onClick={activeSection ? undefined : () => selectSection(section.label)} onKeyDown={activeSection ? undefined : (event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); selectSection(section.label); } }} />
          {!activeSection && <text x={section.labelPosition.x} y={section.labelPosition.y} textAnchor="middle" dominantBaseline="middle" fontSize={radialLayout ? Math.max(14, markerSize * 3) : Math.max(10, Math.min(24, markerSize * 2.2))} fontWeight="800" fill="#fff" stroke="rgba(20,20,30,.75)" strokeWidth="1.5" paintOrder="stroke" pointerEvents="none">{section.displayName.replace(/\s*구역$/, "")}</text>}
        </g>)}
        {activeSection && rows.map(({ row, x, y, fontSize, textAnchor }) => <text key={row} x={x} y={y} textAnchor={textAnchor} dominantBaseline="middle" fontSize={fontSize} fontWeight="700" fill="currentColor">{row}열</text>)}
        {activeSection && displaySeats.map((seat) => <g key={seat.venueSeatId}>
          <rect x={Number(seat.posX) - markerSize / 2} y={Number(seat.posY) - markerSize / 2} width={markerSize} height={markerSize} rx={markerSize * 0.15} fill={sectionColorFor(seat.sectionLabel, sectionLabels)} />
          <text x={seat.posX} y={seat.posY} textAnchor="middle" dominantBaseline="middle" fontSize={markerSize * 0.58} fontWeight="700" fill="#fff" pointerEvents="none">{seat.seatNumber}</text>
        </g>)}
      </svg>
      <div className="fq-row" aria-label="구역 범례" style={{ flexWrap: "wrap", gap: 8 }}>
        {sections.map(({ label, displayName, items }) => <button type="button" key={label} className="fq-btn is-ghost is-sm" aria-pressed={activeSection?.label === label} onClick={() => selectSection(activeSection?.label === label ? null : label)} style={{ display: "inline-flex", alignItems: "center", gap: 7, cursor: "pointer", borderRadius: 10, background: activeSection?.label === label ? "var(--ux-accent-soft)" : undefined, boxShadow: activeSection?.label === label ? "inset 0 0 0 1px var(--ux-accent)" : undefined }}><i aria-hidden="true" style={{ width: 9, height: 9, borderRadius: 3, background: sectionColorFor(label, sectionLabels), opacity: 0.85 }} />{displayName} · {items.length.toLocaleString()}석</button>)}
      </div>
    </div>
  );
}
