"use client";

import { useCallback, useEffect, useRef, useState } from "react";
import { api, ApiError } from "@/lib/api";
import { validPass, type QueuePass, type Waiting } from "./queue";

type Response = Omit<Waiting, "receivedAt"> | ({ status: "ADMITTED" } & QueuePass);
type State = { kind: "loading" | "disabled" } | { kind: "admitted"; value: QueuePass } | { kind: "waiting"; value: Waiting } | { kind: "not-open"; opensAt: string } | { kind: "error"; message: string };

export function useTicketQueue(id: number, memberId: number | undefined) {
  const [state, setState] = useState<State>({ kind: "loading" });
  const [attempt, setAttempt] = useState(0);
  const generation = useRef(0);
  const reentering = useRef(false);
  const waitingTicket = useRef<string | undefined>(undefined);
  const previousKey = useRef<string | null>(null);
  const key = `fanq.ticketQueue.${memberId}.${id}`;
  const clear = useCallback(() => { try { sessionStorage.removeItem(key); } catch {} }, [key]);
  const reenter = useCallback(() => { if (reentering.current) return; reentering.current = true; waitingTicket.current = undefined; clear(); setState({ kind: "loading" }); setAttempt((n) => n + 1); }, [clear]);
  const retry = useCallback(() => { setState({ kind: "loading" }); setAttempt((n) => n + 1); }, []);

  useEffect(() => {
    if (previousKey.current !== key) { waitingTicket.current = undefined; reentering.current = false; previousKey.current = key; }
    if (memberId == null) { setState({ kind: "loading" }); return; }
    const current = ++generation.current;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let stored: QueuePass | null = null;
    try { stored = JSON.parse(sessionStorage.getItem(key) ?? "null") as QueuePass | null; } catch { /* 저장값이 손상되면 다시 진입 */ }
    if (validPass(stored, Date.now())) { reentering.current = false; setState({ kind: "admitted", value: stored }); return () => { generation.current++; }; }
    clear();
    const enter = async (ticket?: string) => {
      try {
        const result = await api<Response>(`/api/performances/${id}/queue${ticket ? "/status" : ""}`, ticket ? { headers: { "Queue-Ticket": ticket } } : { method: "POST" });
        if (generation.current !== current) return;
        if (result.status === "ADMITTED") {
          reentering.current = false;
          waitingTicket.current = undefined;
          const value = { pass: result.pass, passExpiresAt: result.passExpiresAt };
          try { sessionStorage.setItem(key, JSON.stringify(value)); } catch { /* 메모리에서 사용 */ }
          setState({ kind: "admitted", value });
        } else {
          waitingTicket.current = result.ticket;
          const value = { ...result, receivedAt: Date.now() };
          setState({ kind: "waiting", value });
          timer = setTimeout(() => { void enter(result.ticket); }, Math.max(500, result.pollAfterMs));
        }
      } catch (reason) {
        if (generation.current !== current) return;
        const error = reason instanceof ApiError ? reason : new ApiError(0, {});
        if (error.status === 404 && !ticket) { reentering.current = false; setState({ kind: "disabled" }); }
        else if (error.code === "TICKET_QUEUE_REENTRY_REQUIRED") { waitingTicket.current = undefined; void enter(); }
        else if (error.code === "BOOKING_NOT_OPEN" && typeof error.details?.bookingOpensAt === "string" && Number.isFinite(Date.parse(error.details.bookingOpensAt))) {
          const opensAt = error.details.bookingOpensAt;
          setState({ kind: "not-open", opensAt });
          timer = setTimeout(() => { void enter(); }, Math.max(0, Date.parse(opensAt) - Date.now()));
        } else { reentering.current = false; setState({ kind: "error", message: error.code === "TICKET_QUEUE_TOO_MANY_WAITING" ? "다른 창에서 이미 대기 중이에요." : error.message }); }
      }
    };
    // Strict Mode의 개발용 effect 재실행에서 번호를 두 번 발급하지 않는다.
    timer = setTimeout(() => { void enter(waitingTicket.current); }, 0);
    return () => { generation.current++; if (timer) clearTimeout(timer); };
  }, [id, memberId, key, attempt, clear]);

  useEffect(() => {
    if (state.kind !== "waiting") return;
    const warn = (event: BeforeUnloadEvent) => { event.preventDefault(); event.returnValue = ""; };
    window.addEventListener("beforeunload", warn);
    return () => window.removeEventListener("beforeunload", warn);
  }, [state.kind]);

  return { state, reenter, retry, ready: state.kind === "admitted" || state.kind === "disabled", headers: state.kind === "admitted" ? { "Queue-Pass": state.value.pass } : undefined };
}
