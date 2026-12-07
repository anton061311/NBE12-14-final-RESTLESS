"use client";

import Link from "next/link";
import { useCallback, useEffect, useMemo, useRef, useState } from "react";
import { useToast } from "@/components/Toast";
import { ApiError, api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { burstFrom } from "@/lib/confetti";
import { countdown, msLeft, won } from "@/lib/format";
import { useLoad, useNow } from "@/lib/hooks";
import { checkoutHref } from "@/lib/orders";
import type { TicketBookingAvailability, TicketCheckoutResponse, TicketReservationInfo, TicketSeatInfo, TicketSeatState } from "@/lib/types";
import { isLocalArcSample, isRadialLayout, mapBounds, numberedSectionNames, radialLayoutCenter, sectionLabelPosition, sectionName, sectionOutline, seatPitch, spacedMapSeats } from "./seat-map";
import { mergeSeatStates } from "./seat-state";
import { estimatedAhead } from "./queue";
import { useTicketQueue } from "./use-ticket-queue";
import { clearPendingReservation, loadPendingReservation, savePendingReservation, type PendingReservation } from "./pending-reservation";
import "./seats.css";

const GRADE_COLOR: Record<string, string> = { VIP: "#B04FD0", R: "#6A57F2", S: "#2F8FE0", A: "#1FB89A" };
// 창 포커스로 구매 가능 정보를 다시 조회하는 최소 간격.
const AVAILABILITY_FOCUS_REFRESH_MS = 30_000;

export default function SeatsView({ id, max, concertId }: { id: number; max: number; concertId: string | null }) {
  const now = useNow();
  const toast = useToast();
  const { profile } = useAuth();
  const queue = useTicketQueue(id, profile?.memberId);
  const cachedSeats = useRef<TicketSeatInfo[]>([]);
  const cachedAvailability = useRef<TicketBookingAvailability | null>(null);
  const protectedApi = async <T,>(path: string, options: Parameters<typeof api>[1] = {}) => {
    try { return await api<T>(path, { ...options, headers: { ...options.headers, ...queue.headers } }); }
    catch (error) {
      if (error instanceof ApiError && error.code === "TICKET_QUEUE_ADMISSION_REQUIRED") queue.reenter();
      throw error;
    }
  };
  const seats = useLoad(() => profile && queue.ready ? protectedApi<TicketSeatInfo[]>(`/api/performances/${id}/seats`) : Promise.resolve(profile ? cachedSeats.current : []), [id, profile?.memberId, queue.ready, queue.state.kind === "admitted" ? queue.state.value.pass : null]);
  if (queue.ready && seats.data) cachedSeats.current = seats.data;
  const seatsRef = useRef(seats);
  seatsRef.current = seats;
  const refreshInFlight = useRef(false);
  const refreshVersion = useRef(0);
  const availability = useLoad(() => profile && queue.ready ? protectedApi<TicketBookingAvailability>(`/api/performances/${id}/booking-availability`) : Promise.resolve(profile ? cachedAvailability.current : null), [id, profile?.memberId, queue.ready, queue.state.kind === "admitted" ? queue.state.value.pass : null]);
  if (queue.ready && availability.data) cachedAvailability.current = availability.data;
  // 창으로 돌아올 때는 마지막 조회 뒤 일정 시간이 지났을 때만 다시 조회한다(#570). 탭을 오갈 때마다 요청하지 않는다.
  // 선점 실패·취소 직후에는 아래에서 바로 다시 조회한다. 선점할 때 서버가 한도와 활성 예약을 다시 검사한다.
  const availabilityLoadedAt = useRef(0);
  useEffect(() => { if (availability.data) availabilityLoadedAt.current = Date.now(); }, [availability.data]);
  const [picked, setPicked] = useState<number[]>([]);
  const [hold, setHold] = useState<TicketReservationInfo | null>(null);
  const [checkout, setCheckout] = useState<TicketCheckoutResponse | null>(null);
  const [busy, setBusy] = useState(false);
  const [pollError, setPollError] = useState(false);
  const [refreshingSeats, setRefreshingSeats] = useState(false);
  const [reserveRetry, setReserveRetry] = useState<PendingReservation | null>(null);
  const [restoredScope, setRestoredScope] = useState<string | null>(null);
  const ctaRef = useRef<HTMLButtonElement>(null);
  const hallRef = useRef<HTMLDivElement>(null);
  const [focusedSection, setFocusedSection] = useState<string | null>(null);

  const list = seats.data ?? [];
  const active = availability.data?.activeReservation ?? null;
  const remaining = availability.data?.remaining ?? 0;
  const reservationScope = profile ? `${profile.memberId}:${id}` : null;
  const storageReady = reservationScope !== null && restoredScope === reservationScope;
  const selectionBlocked = !queue.ready || !availability.data || !!active || !!hold || !!reserveRetry || !storageReady || pollError;
  const sampleLayout = isLocalArcSample(list);
  const radialLayout = useMemo(() => isRadialLayout(list), [list]);
  const radialCenter = useMemo(() => radialLayout ? radialLayoutCenter(list) : null, [radialLayout, list]);
  const circularLayout = radialLayout && list.length >= 9000;
  const displayedSeats = useMemo(() => spacedMapSeats(list), [list]);
  const numberedNames = useMemo(() => numberedSectionNames(list.map((seat) => seat.sectionLabel)), [list]);
  const displaySectionName = useCallback((label: string) => numberedNames.get(label) ?? sectionName(label), [numberedNames]);
  const radialRows = useMemo(() => {
    if (!radialLayout || circularLayout || !radialCenter) return null;
    const groups = new Map<string, number[]>();
    for (const seat of list) {
      const angle = Math.atan2(Number(seat.posY) - radialCenter.y, Number(seat.posX) - radialCenter.x);
      const key = `${seat.sectionLabel}/${seat.rowLabel}`;
      groups.set(key, [...(groups.get(key) ?? []), angle]);
    }
    const centers = new Map<string, number>();
    for (const [key, angles] of groups) centers.set(key, Math.atan2(
      angles.reduce((sum, angle) => sum + Math.sin(angle), 0),
      angles.reduce((sum, angle) => sum + Math.cos(angle), 0),
    ));
    const innerRadius = Math.min(...list.map((seat) => Math.hypot(
      Number(seat.posX) - radialCenter.x, Number(seat.posY) - radialCenter.y,
    )));
    return { centers, innerRadius };
  }, [radialLayout, circularLayout, radialCenter, list]);
  const sections = useMemo(() => {
    const grouped = new Map<string, TicketSeatInfo[]>();
    displayedSeats.forEach((s) => grouped.set(s.sectionLabel, [...(grouped.get(s.sectionLabel) ?? []), s]));
    return [...grouped.entries()].map(([label, items]) => ({
      label,
      name: displaySectionName(label),
      items,
      outline: sectionOutline(items, sampleLayout, radialCenter),
      labelPosition: sectionLabelPosition(items, sampleLayout, radialCenter),
    }));
  }, [displayedSeats, sampleLayout, radialCenter, displaySectionName]);
  const activeSection = sections.find((s) => s.label === focusedSection);
  const focusedGrid = activeSection && radialLayout && radialCenter ? (() => {
    if (circularLayout) return activeSection.items.map((seat) => ({ ...seat,
      posX: (Number(seat.posX) - radialCenter.x) * 7.5,
      posY: (Number(seat.posY) - radialCenter.y) * 7.5 }));
    if (radialRows) return activeSection.items.map((seat) => {
      const x = Number(seat.posX) - radialCenter.x;
      const y = Number(seat.posY) - radialCenter.y;
      const radius = Math.hypot(x, y);
      const angle = Math.atan2(y, x);
      const key = `${seat.sectionLabel}/${seat.rowLabel}`;
      const rowCenterAngle = radialRows.centers.get(key) ?? angle;
      const angleOffset = Math.atan2(Math.sin(angle - rowCenterAngle), Math.cos(angle - rowCenterAngle));
      const scaledRadius = radialRows.innerRadius * 12 + (radius - radialRows.innerRadius) * 9;
      const scaledAngle = rowCenterAngle + angleOffset * (radius * 12 / scaledRadius);
      return { ...seat, posX: scaledRadius * Math.cos(scaledAngle), posY: scaledRadius * Math.sin(scaledAngle) };
    });
    return activeSection.items.map((seat) => ({ ...seat,
      posX: (Number(seat.posX) - radialCenter.x) * 12,
      posY: (Number(seat.posY) - radialCenter.y) * 12 }));
  })() : null;
  const focusItems = focusedGrid ?? activeSection?.items;
  const seatSize = focusedGrid ? (circularLayout ? 24 : 20) : sampleLayout ? (activeSection ? 16 : 10) : radialLayout ? 2.3 : activeSection ? Math.min(16, Math.max(4, seatPitch(activeSection.items) * 0.8)) : 10;
  const innermostRow = circularLayout ? Math.min(...list.map((seat) => Number(seat.rowLabel))) : null;
  const sizeForSeat = (seat: TicketSeatInfo) => focusedGrid && circularLayout && Number(seat.rowLabel) !== innermostRow ? 32 : seatSize;
  const focusedRows = focusedGrid ? [...new Set(focusedGrid.map((seat) => seat.rowLabel))].map((row) => {
    const rowSeats = focusedGrid.filter((seat) => seat.rowLabel === row);
    let endpoint = rowSeats.reduce((a, b) => Number(a.posX) < Number(b.posX) ? a : b);
    let dx: number, dy: number;
    if (circularLayout) {
      // x 좌표가 가장 작은 좌석은 원의 왼쪽 끝 구간에서 행 중앙일 수 있다.
      // 원형 행의 각도를 풀어 같은 쪽 끝 좌석을 고르고, 행 바깥으로 번호를 뺀다.
      const angles = rowSeats.map((seat) => Math.atan2(Number(seat.posY), Number(seat.posX)));
      const middleAngle = Math.atan2(angles.reduce((sum, angle) => sum + Math.sin(angle), 0),
        angles.reduce((sum, angle) => sum + Math.cos(angle), 0));
      endpoint = rowSeats.reduce((chosen, seat) => {
        const angle = Math.atan2(Number(seat.posY), Number(seat.posX));
        const offset = Math.atan2(Math.sin(angle - middleAngle), Math.cos(angle - middleAngle));
        const chosenAngle = Math.atan2(Number(chosen.posY), Number(chosen.posX));
        const chosenOffset = Math.atan2(Math.sin(chosenAngle - middleAngle), Math.cos(chosenAngle - middleAngle));
        return offset < chosenOffset ? seat : chosen;
      });
      const centerX = rowSeats.reduce((sum, seat) => sum + Number(seat.posX), 0) / rowSeats.length;
      const centerY = rowSeats.reduce((sum, seat) => sum + Number(seat.posY), 0) / rowSeats.length;
      dx = Number(endpoint.posX) - centerX;
      dy = Number(endpoint.posY) - centerY;
    } else {
      const other = rowSeats.reduce((a, b) => Math.hypot(Number(a.posX) - Number(endpoint.posX), Number(a.posY) - Number(endpoint.posY)) > Math.hypot(Number(b.posX) - Number(endpoint.posX), Number(b.posY) - Number(endpoint.posY)) ? a : b);
      dx = Number(endpoint.posX) - Number(other.posX);
      dy = Number(endpoint.posY) - Number(other.posY);
    }
    const length = Math.hypot(dx, dy) || 1;
    const rowSize = sizeForSeat(endpoint);
    const distance = rowSize * 2 + 20;
    return { row, x: Number(endpoint.posX) + dx / length * distance, y: Number(endpoint.posY) + dy / length * distance, size: rowSize };
  }) : [];
  const seatBounds = mapBounds(focusItems ?? displayedSeats, sampleLayout ? 64 : activeSection ? 32 : 64);
  const bounds = focusedRows.length ? (() => {
    const minX = Math.min(seatBounds.x, ...focusedRows.map((label) => label.x - 14));
    const minY = Math.min(seatBounds.y, ...focusedRows.map((label) => label.y - 14));
    const maxX = Math.max(seatBounds.x + seatBounds.width, ...focusedRows.map((label) => label.x + 14));
    const maxY = Math.max(seatBounds.y + seatBounds.height, ...focusedRows.map((label) => label.y + 14));
    return { x: minX, y: minY, width: maxX - minX, height: maxY - minY };
  })() : seatBounds;
  const focusSection = (name: string | null) => {
    setFocusedSection(name);
    hallRef.current?.scrollIntoView({ block: "start", behavior: "instant" });
  };
  const grades = useMemo(() => {
    const m = new Map<string, number>();
    list.forEach((s) => m.set(s.grade, s.price));
    return [...m.entries()];
  }, [list]);
  const displayedSeatIds = !hold && active ? active.seats.map((s) => s.seatId) : picked;
  const pickedSeats = list.filter((s) => displayedSeatIds.includes(s.seatId));
  const total = pickedSeats.reduce((a, s) => a + s.price, 0);
  const holdLeft = hold ? msLeft(hold.holdExpiresAt, now) : 0;

  useEffect(() => {
    if (!profile) { setReserveRetry(null); setPicked([]); setRestoredScope(null); return; }
    const pending = loadPendingReservation(profile.memberId, id);
    setReserveRetry(pending);
    setPicked(pending?.seatIds ?? []);
    setRestoredScope(`${profile.memberId}:${id}`);
  }, [profile?.memberId, id]);

  useEffect(() => {
    if (!profile || !storageReady || !active || !reserveRetry) return;
    const activeIds = active.seats.map((seat) => seat.seatId).sort((a, b) => a - b);
    const pendingIds = [...reserveRetry.seatIds].sort((a, b) => a - b);
    if (activeIds.length === pendingIds.length && activeIds.every((seatId, index) => seatId === pendingIds[index])) {
      clearPendingReservation(profile.memberId, id);
      setReserveRetry(null);
    }
  }, [profile?.memberId, id, storageReady, active, reserveRetry]);

  const refreshSeatStates = async () => {
    if (refreshInFlight.current || seatsRef.current.data === null || seatsRef.current.loading) return;
    const version = refreshVersion.current;
    refreshInFlight.current = true;
    setRefreshingSeats(true);
    try {
      const states = await protectedApi<TicketSeatState[]>(`/api/performances/${id}/seats/status`);
      if (version !== refreshVersion.current) return;
      const current = seatsRef.current;
      if (!current.loading && current.data !== null) {
        const updated = mergeSeatStates(current.data, states);
        if (updated) current.setData(updated);
        else await current.reload();
        if (version === refreshVersion.current) setPollError(false);
      }
    } catch {
      if (version === refreshVersion.current) setPollError(true);
    } finally {
      refreshInFlight.current = false;
      if (version === refreshVersion.current) setRefreshingSeats(false);
    }
  };

  useEffect(() => {
    if (!profile || !queue.ready) return;
    refreshVersion.current += 1;
    setPollError(false);
    setRefreshingSeats(false);
    const refreshAvailability = () => {
      if (Date.now() - availabilityLoadedAt.current < AVAILABILITY_FOCUS_REFRESH_MS) return;
      void availability.reload().catch(() => undefined);
    };
    window.addEventListener("focus", refreshAvailability);
    return () => { refreshVersion.current += 1; window.removeEventListener("focus", refreshAvailability); };
  }, [profile?.memberId, id, queue.ready]);

  const toggle = (s: TicketSeatInfo) => {
    if (selectionBlocked || (s.status !== "AVAILABLE" && !picked.includes(s.seatId))) return;
    if (!picked.includes(s.seatId) && picked.length >= remaining) {
      toast(`추가로 ${remaining}매까지 선택할 수 있어요`, "err");
      return;
    }
    setPicked((p) => {
      if (p.includes(s.seatId)) return p.filter((x) => x !== s.seatId);
      if (p.length >= remaining) return p;
      return [...p, s.seatId];
    });
  };

  const reserve = async (retry?: PendingReservation) => {
    if (!profile || !storageReady || !availability.data || active || pollError || (!retry && picked.length > remaining)) return;
    const request = retry ?? { key: crypto.randomUUID(), seatIds: [...picked] };
    if (!savePendingReservation(profile.memberId, id, request)) {
      toast("선점 요청을 저장하지 못했어요. 브라우저 저장 공간을 확인한 뒤 다시 시도해 주세요.", "err");
      return;
    }
    setReserveRetry(request);
    setBusy(true);
    try {
      const data = await protectedApi<TicketReservationInfo>("/api/ticket-reservations", { method: "POST", idempotent: request.key, body: { performanceId: id, seatIds: request.seatIds } });
      clearPendingReservation(profile.memberId, id);
      setReserveRetry(null);
      if (data.status !== "HELD" || msLeft(data.holdExpiresAt, Date.now()) <= 0) {
        setPicked([]);
        setPollError(true);
        void availability.reload().catch(() => undefined);
        toast("이전 선점의 현재 상태를 다시 확인해 주세요.", "info");
        return;
      }
      setHold(data);
      burstFrom(ctaRef.current);
      toast("좌석을 선점했어요. 제한 시간 안에 결제해 주세요.", "ok");
    } catch (e) {
      const err = e as ApiError;
      if (err.code === "TICKET_QUEUE_ADMISSION_REQUIRED") return;
      toast(err.code === "SEAT_UNAVAILABLE" ? "이미 선점된 좌석이 있어요. 다른 좌석을 골라 주세요." : err.message, "err");
      if (err.code === "SEAT_UNAVAILABLE" || err.code === "IDEMPOTENCY_KEY_CONFLICT") {
        clearPendingReservation(profile.memberId, id); setReserveRetry(null); setPicked([]); setPollError(true);
      }
      if (!err.isUnavailable) void availability.reload().catch(() => undefined);
    } finally {
      setBusy(false);
    }
  };

  const doCheckout = async () => {
    const reservationId = hold?.reservationId ?? active?.reservationId;
    if (!reservationId) return;
    setBusy(true);
    try {
      const data = await api<TicketCheckoutResponse>(`/api/ticket-reservations/${reservationId}/checkout`, { method: "POST" });
      setCheckout(data);
            burstFrom(ctaRef.current);
    } catch (e) {
      toast((e as ApiError).message, "err");
    } finally {
      setBusy(false);
    }
  };

  const cancel = async () => {
    const reservationId = hold?.reservationId ?? active?.reservationId;
    if (!reservationId) return;
    try {
      await api(`/api/ticket-reservations/${reservationId}`, { method: "DELETE" });
    } catch (e) {
      toast((e as ApiError).message, "err");
      return;
    }
    setHold(null);
    setCheckout(null);
    setPicked([]);
    setPollError(true);
    await availability.reload().catch(() => undefined);
    toast("선점을 취소했어요");
  };

  if (profile && !queue.ready && !hold && !active && !checkout) {
    return <div className="fq-seats"><Link href={concertId ? `/concerts/detail?id=${concertId}` : "/concerts"} className="fq-back" onClick={(event) => { if (queue.state.kind === "waiting" && !window.confirm("이 화면을 벗어나면 순번이 사라집니다. 이동할까요?")) event.preventDefault(); }}>← 회차 선택</Link><section className="fq-card is-pad fq-queue" aria-live="polite">
      {queue.state.kind === "waiting" ? <><h2>입장 순서를 기다리고 있어요</h2><p>내 번호 <strong>{queue.state.value.number.toLocaleString()}</strong></p><p>앞에 약 <strong>{estimatedAhead(queue.state.value, now).toLocaleString()}명</strong> 남았어요</p><p>예상 입장 시각: {new Date(queue.state.value.admitAt).toLocaleTimeString("ko-KR")}</p><p className="fq-muted">이 화면을 벗어나면 순번이 사라집니다.</p></> : queue.state.kind === "not-open" ? <><h2>아직 예매 시작 전이에요</h2><p>예매 오픈까지 {countdown(queue.state.opensAt, now)}</p><button className="fq-btn is-block" disabled>예매 시작 전</button></> : queue.state.kind === "error" ? <><h2>입장할 수 없어요</h2><p role="alert">{queue.state.message}</p><button className="fq-btn is-block" onClick={queue.retry}>다시 시도</button></> : <p>입장 순서를 확인하고 있어요…</p>}
    </section></div>;
  }
  return (
    <div className="fq-seats">
      <Link href={concertId ? `/concerts/detail?id=${concertId}` : "/concerts"} className="fq-back">
        ← 회차 선택
      </Link>
      {queue.state.kind === "admitted" && msLeft(queue.state.value.passExpiresAt, now) <= 60_000 && <p role="status" className="fq-note">입장 시간이 곧 끝나요. 이미 선점한 좌석은 결제를 계속할 수 있어요.</p>}
      {list.length > 0 && list.every((seat) => seat.status !== "AVAILABLE") && <p className="fq-note">남은 좌석이 없어요. 취소나 만료로 좌석이 나오면 선택할 수 있어요.</p>}
      <div className="fq-seats-grid">
        <div ref={hallRef} className="fq-card fq-hall">
          <div className="fq-between fq-map-heading"><div><h2 className="fq-sub">{activeSection ? `${activeSection.name} 확대 보기` : "좌석 선택"}</h2><p className="fq-muted">{activeSection ? `무대는 ${circularLayout ? "중앙" : "위쪽"}에 있어요, 선택한 좌석은 구역을 바꿔도 유지돼요` : "구역을 고르고, 마음에 드는 좌석을 눌러 주세요"}</p></div><button type="button" className="fq-btn is-ghost fq-map-reset" disabled={!activeSection} onClick={() => focusSection(null)}>전체 보기 ↗</button></div>
          {!!sections.length && <div className="fq-map-meta"><span>전체 <b>{sections.length}개 구역</b>, {list.length}석</span><span>{activeSection ? `${activeSection.name}, ${activeSection.items.length}석` : "구역 이름을 눌러 확대할 수 있어요"}</span></div>}
          {pollError && <p role="alert" className="fq-note">좌석 상태를 다시 확인해 주세요. 좌석 배치도의 새로고침 버튼을 눌러 주세요.</p>}
          {sampleLayout && <p className="fq-sample-notice"><b>개발용 가상 배치</b> 올림픽홀을 참고한 반원형 샘플이에요. 실제 공식 구역, 좌석번호, 수용 인원, 시야와는 달라요.</p>}
          {!circularLayout && <div className="fq-stage">STAGE</div>}
            <div className={`fq-hall-map ${activeSection && !sampleLayout ? "is-zoomed" : "is-overview"}${!activeSection && list.length === 1000 ? " is-wide-layout" : ""}`} role="group" aria-label="좌석 배치도">
            {!profile ? <p className="fq-map-empty fq-muted">로그인하면 좌석 배치와 예매 가능한 좌석을 확인할 수 있어요.</p> : seats.error ? <div className="fq-map-empty" role="alert"><p>좌석을 불러오지 못했어요.</p><button type="button" className="fq-btn is-ghost" onClick={() => { void seats.reload().catch(() => undefined); }}>다시 불러오기</button></div> : !list.length ? <p className="fq-map-empty fq-muted">{seats.loading ? "좌석을 불러오는 중이에요…" : "아직 판매 좌석이 없어요."}</p> : <svg role="group" className="fq-seat-svg" viewBox={`${bounds.x} ${bounds.y} ${bounds.width} ${bounds.height}`} aria-label={activeSection ? `${activeSection.name} 좌석` : "전체 구역 좌석"}>
            {sections.map((section, index) => focusedGrid && activeSection?.label !== section.label ? null : <g key={section.label} className={activeSection && activeSection.label !== section.label ? "fq-section-dim" : undefined}>
              <path d={focusedGrid ? sectionOutline(focusedGrid, false, null, true) : activeSection?.label === section.label && sampleLayout ? sectionOutline(section.items, true, null, true) : activeSection && radialLayout ? sectionOutline(section.items) : section.outline} className={`fq-section-outline${activeSection?.label === section.label ? " is-active" : ""}`}
                style={!activeSection ? { fill: `hsl(${(index * 137.5) % 360} 58% 60% / 0.2)`, stroke: `hsl(${(index * 137.5) % 360} 58% 72% / 0.65)` } : undefined}
                role={activeSection ? undefined : "button"} aria-label={activeSection ? undefined : `${section.name} 확대`} tabIndex={activeSection ? undefined : 0} onClick={activeSection ? undefined : () => focusSection(section.label)} onKeyDown={activeSection ? undefined : (e) => { if (e.key === "Enter" || e.key === " ") { e.preventDefault(); focusSection(section.label); } }} />
              {!activeSection && <text x={section.labelPosition.x} y={section.labelPosition.y} className="fq-map-section-name" style={list.length === 1000 ? { fontSize: "28px" } : undefined}>{section.name.replace(/\s*구역$/, "")}</text>}
              {activeSection?.label === section.label && (focusedGrid ? focusedRows.map(({ row, x, y }) => <text key={row} x={x} y={y} className="fq-map-row" style={{ fontSize: "14.4px" }} textAnchor="middle" dominantBaseline="central">{row}열</text>) : [...new Set((focusItems ?? section.items).map((s) => s.rowLabel))].map((row) => {
                const rowSeats = (focusItems ?? section.items).filter((s) => s.rowLabel === row);
                const first = rowSeats.reduce((a, b) => Number(a.posX) < Number(b.posX) ? a : b);
                const center = sampleLayout ? { x: 450, y: 80 } : radialCenter;
                const angle = center ? Math.atan2(Number(first.posY) - center.y, Number(first.posX) - center.x) : 0;
                const distance = seatSize / 2 + (radialLayout ? 3 : 12);
                const x = Number(first.posX) + (center ? -Math.sin(angle) * distance : -distance);
                const y = Number(first.posY) + (center ? Math.cos(angle) * distance : 0);
                return <text key={row} x={x} y={y} className="fq-map-row" style={{ fontSize: radialLayout ? `${seatSize * 0.45}px` : "7px" }} textAnchor="middle" dominantBaseline="central">{row}열</text>;
              }))}
            </g>)}
            {circularLayout && !activeSection && radialCenter && <g className="fq-stage-center" aria-label="중앙 무대">
              <rect x={radialCenter.x - 58} y={radialCenter.y - 18} width="116" height="36" rx="8" />
              <text x={radialCenter.x} y={radialCenter.y + 4}>STAGE</text>
            </g>}
            {(focusedGrid ?? displayedSeats).map((s) => {
              if (!activeSection) return null;
              const size = sizeForSeat(s);
              const mine = picked.includes(s.seatId);
              const off = s.status !== "AVAILABLE" && !mine;
              const dimmed = !!activeSection && activeSection.label !== s.sectionLabel;
              const name = displaySectionName(s.sectionLabel);
              return (
                <foreignObject key={s.seatId} x={Number(s.posX) - size / 2} y={Number(s.posY) - size / 2} width={size} height={size} className={dimmed ? "fq-section-dim" : undefined}>
                <button
                  type="button"
                  className={`fq-seat${radialLayout ? " is-dense" : ""}${mine ? " is-mine" : ""}${off ? " is-off" : ""}${hold && mine ? " is-held" : ""}`}
                  style={{ "--g": GRADE_COLOR[s.grade] ?? "#6A57F2", fontSize: radialLayout ? `${size * 0.45}px` : undefined } as React.CSSProperties}
                  disabled={off || selectionBlocked || dimmed}
                  aria-pressed={mine}
                  aria-label={`${name} ${s.rowLabel}열 ${s.seatNumber}번, ${s.grade}석 ${won(s.price)}${off ? ", 선택 불가" : ""}`}
                  title={`${name} ${s.rowLabel}열 ${s.seatNumber}번, ${s.grade}석 ${won(s.price)}`}
                  onClick={() => toggle(s)}
                >{s.seatNumber}</button>
                </foreignObject>
              );
            })}
            </svg>}
            <button type="button" className="fq-seat-refresh" aria-label={refreshingSeats ? "좌석 상태 갱신 중" : "좌석 상태 새로고침"} title={refreshingSeats ? "갱신 중…" : "좌석 상태 새로고침"} disabled={!profile || seats.data === null || seats.loading || refreshingSeats} onClick={() => { void refreshSeatStates(); }}>
              <svg aria-hidden="true" width="20" height="20" viewBox="0 0 24 24" fill="none" stroke="currentColor" strokeWidth="2" strokeLinecap="round" strokeLinejoin="round"><path d="M20 7v5h-5"/><path d="M19 12a7 7 0 1 0-2.1 5"/></svg>
            </button>
          </div>
          {!!sections.length && <section className="fq-section-picker" aria-label="구역 선택"><div className="fq-between"><h3 className="fq-sub">구역 둘러보기</h3><span className="fq-muted">클릭하면 강조, 확대돼요</span></div><div className="fq-section-options">{sections.map((section) => {
            const available = section.items.filter((s) => s.status === "AVAILABLE").length;
            const prices = section.items.map((s) => s.price);
            const current = activeSection?.label === section.label;
            const sectionTitle = section.name.endsWith("구역") ? section.name : `${section.name}구역`;
            return <button type="button" key={section.label} className={`fq-section-option${current ? " is-current" : ""}`} aria-pressed={current} onClick={() => focusSection(section.label)}><span className="fq-between"><strong>{sectionTitle}</strong><span aria-hidden="true">{current ? "✓" : "↗"}</span></span><span>{current ? "보고 있는 구역, " : ""}총 {section.items.length}석, 가능 {available}석</span><small>{won(Math.min(...prices))}{Math.min(...prices) !== Math.max(...prices) ? `~${won(Math.max(...prices))}` : ""}</small></button>;
          })}</div><p className="fq-map-caption">좌석 선택만으로는 선점되지 않아요. ‘좌석 선점’을 눌러야 선점돼요. 잔여석은 주기적으로 갱신되며 선점 시 다시 확인해요.</p></section>}
          <div className="fq-legend">
            {grades.map(([g, price]) => (
              <span key={g}>
                <i style={{ background: GRADE_COLOR[g] ?? "#6A57F2" }} />
                {g}석 {won(price)}
              </span>
            ))}
            <span>
              <i className="is-off" />
              선택 불가
            </span>
          </div>
        </div>

        <aside className="fq-card is-pad fq-cart">
          {!checkout && active && !hold ? (
            <div className="fq-done">
              <h3>이 회차에 진행 중인 예약이 있어요</h3>
              <p className="fq-muted">예약번호 #{active.reservationId}, {active.seats.length}석</p>
              {active.status === "HELD" ? <>
                <p>선점 남은 시간: {countdown(active.holdExpiresAt, now)}</p>
                <button className="fq-btn is-grad is-block" disabled={busy || active.holdExpired || msLeft(active.holdExpiresAt, now) <= 0} onClick={doCheckout}>결제 이어가기</button>
                <button className="fq-btn is-ghost is-block" disabled={busy} onClick={cancel}>선점 취소</button>
              </> : <>
                <p className="fq-muted">{active.status === "RECONCILING" ? "결제 결과를 확인하고 있어요." : "결제가 진행 중이에요."} 결제 진행 후에는 선점 취소를 할 수 없어요.</p>
                {active.orderId && <Link className="fq-btn is-grad is-block" href={`/checkout?order=${active.orderId}`}>주문, 결제 확인</Link>}
              </>}
            </div>
          ) : checkout ? (
            <div className="fq-done">
              <div className="fq-done-ico">Q</div>
              <h3>결제를 진행해 주세요</h3>
              <p className="fq-muted">주문번호 #{checkout.orderId}</p>
              <dl className="fq-kv">
                <dt>결제 금액</dt>
                <dd className="fq-num">{won(checkout.totalAmount)}</dd>
                <dt>결제 기한</dt>
                <dd className="fq-num">{countdown(checkout.paymentExpiresAt, now)}</dd>
              </dl>
              <Link
                className="fq-btn is-grad is-block"
                href={checkoutHref({
                  orderId: checkout.orderId,
                  kind: "TICKET",
                  title: `공연 좌석 ${pickedSeats.length}석 (${pickedSeats.map((s) => `${displaySectionName(s.sectionLabel)} ${s.rowLabel}-${s.seatNumber}`).join(", ")})`,
                  amount: checkout.totalAmount,
                  paymentExpiresAt: checkout.paymentExpiresAt,
                })}
              >
                결제하기
              </Link>
              <p className="fq-muted">결제 진입 후에는 선점 취소를 할 수 없어요.</p>
            </div>
          ) : (
            <>
              <div className="fq-between">
                <h3 className="fq-sub" style={{ margin: 0 }}>
                  선택한 좌석
                </h3>
                <span className="fq-chip">
                  {picked.length} / {availability.data?.remaining ?? "-"}
                </span>
              </div>
              {profile && <p className="fq-muted">{availability.error ? "구매 한도를 불러오지 못했어요." : availability.data ? `회차당 ${availability.data.maximum}매, 구매 확정 ${availability.data.confirmed}매, 추가 가능 ${availability.data.remaining}매` : "구매 한도를 확인하고 있어요…"}</p>}
              {availability.error && <button className="fq-btn is-ghost is-block" onClick={() => { void availability.reload().catch(() => undefined); }}>다시 확인</button>}
              {hold ? (
                <div className={`fq-hold${holdLeft < 60_000 ? " is-urgent" : ""}`}>
                  <span>좌석 선점 남은 시간</span>
                  <b className="fq-num">{countdown(hold.holdExpiresAt, now)}</b>
                </div>
              ) : null}
              <ul className="fq-picked">
                {pickedSeats.length === 0 ? <li className="fq-muted">배치도에서 좌석을 눌러 골라 주세요</li> : null}
                {pickedSeats.map((s) => (
                  <li key={s.seatId}>
                    <i style={{ background: GRADE_COLOR[s.grade] ?? "#6A57F2" }} />
                    <span>
                      {displaySectionName(s.sectionLabel)} {s.rowLabel}열 {s.seatNumber}번 <small>{s.grade}석</small>
                    </span>
                    <b className="fq-num">{won(s.price)}</b>
                  </li>
                ))}
              </ul>
              <div className="fq-between fq-total">
                <span>합계</span>
                <b className="fq-num">{won(total)}</b>
              </div>
              {!profile ? (
                <Link href={`/login?next=${encodeURIComponent(`/performances?id=${id}&max=${max}&concert=${concertId ?? ""}`)}`} className="fq-btn is-block">
                  로그인하고 예매하기
                </Link>
              ) : hold ? (
                <>
                  <button ref={ctaRef} className="fq-btn is-grad is-block" disabled={busy || holdLeft <= 0} onClick={doCheckout}>
                    {holdLeft <= 0 ? "선점 시간이 끝났어요" : "결제 진행하기"}
                  </button>
                  <button className="fq-btn is-ghost is-block" onClick={cancel}>
                    선점 취소
                  </button>
                </>
              ) : (
                <>
                  {reserveRetry && <p className="fq-note" role="status">선점 결과를 확인하지 못했어요. 아래 버튼을 눌러 확인해 주세요.</p>}
                  <button ref={ctaRef} className="fq-btn is-hot is-block" disabled={!queue.ready || !storageReady || !availability.data || !!active || pollError || (!reserveRetry && picked.length > remaining) || (!picked.length && !reserveRetry) || busy} onClick={() => reserve(reserveRetry ?? undefined)}>
                    {busy ? "선점 중…" : reserveRetry ? "선점 결과 다시 확인" : "좌석 선점"}
                  </button>
                </>
              )}
            </>
          )}
        </aside>
      </div>
    </div>
  );
}
