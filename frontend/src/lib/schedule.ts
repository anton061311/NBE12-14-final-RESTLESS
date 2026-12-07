"use client";

import { useEffect, useRef } from "react";
import { msLeft } from "./format";
import type { ConcertDetail, DropSaleStatus } from "./types";

export type SaleState = "UPCOMING" | "ON_SALE" | "ENDED";

/**
 * 공연 판매 상태. 서버가 회차 예매 기간으로 계산한 값을 쓰고, 화면을 연 뒤 오픈이나 마감 시각이 지나면 시각을 따른다.
 * 저장된 status는 예매가 열려도 SCHEDULED로 남으므로 쓰지 않는다.
 */
export function concertSale(c: Pick<ConcertDetail, "saleStatus" | "bookingOpensAt" | "bookingClosesAt">, now: number): SaleState {
  if (c.saleStatus === "ENDED" || (c.bookingClosesAt && msLeft(c.bookingClosesAt, now) <= 0)) return "ENDED";
  if (c.saleStatus === "ON_SALE") return "ON_SALE";
  return c.bookingOpensAt && msLeft(c.bookingOpensAt, now) <= 0 ? "ON_SALE" : "UPCOMING";
}

/**
 * 드롭 판매 상태. 서버 값은 판매 가능한 드롭에 한해 시각만으로 정해지므로, 끝난 드롭이 아니면 시각을 따른다.
 * 화면을 연 시점의 UPCOMING이 오픈 뒤에도 남지 않게 한다.
 */
export function dropSale(d: { saleStatus: DropSaleStatus; opensAt: string; closesAt: string }, now: number): SaleState {
  if (["ENDED", "CLOSED", "SOLD_OUT"].includes(d.saleStatus) || msLeft(d.closesAt, now) <= 0) return "ENDED";
  return msLeft(d.opensAt, now) > 0 ? "UPCOMING" : "ON_SALE";
}

/** 30초 넘게 지난 시각은 서버가 상태를 바꾸지 못한 것으로 보고 건너뛴다. 그 뒤의 다음 시각을 기다린다 */
const STALE_MS = 30_000;

/** 상태가 바뀔 시각 중 가장 이른 것. 방금 지난 시각도 포함해 서버 전이를 다시 확인한다 */
export function nextBoundary(times: (string | null | undefined)[], now: number): string | null {
  let best: string | null = null;
  for (const t of times) {
    if (!t || msLeft(t, now) < -STALE_MS) continue;
    if (best === null || msLeft(t, now) < msLeft(best, now)) best = t;
  }
  return best;
}

const FIRST_DELAY_MS = 1_500;
const RETRIES = 4;
// setTimeout은 약 24.8일을 넘으면 바로 실행되므로 그보다 먼 시각은 기다리지 않는다
const MAX_WAIT_MS = 2_000_000_000;

/**
 * 시작이나 마감 시각이 지나면 화면을 새로고침하지 않아도 서버 상태를 다시 읽는다.
 * 서버 스케줄러가 상태를 바꾸는 데 걸리는 시간을 감안해 1.5초 뒤 읽고, 그대로면 간격을 늘려 몇 번 더 읽는다.
 * refresh는 로딩 화면을 띄우지 않고 데이터만 바꿔야 한다.
 */
export function useRefreshAt(at: string | null | undefined, refresh: () => Promise<unknown>) {
  const refreshRef = useRef(refresh);
  refreshRef.current = refresh;
  useEffect(() => {
    if (!at) return;
    const wait = msLeft(at, Date.now());
    if (Number.isNaN(wait) || wait > MAX_WAIT_MS) return;
    let timer: ReturnType<typeof setTimeout> | undefined;
    let stopped = false;
    const run = (attempt: number, delay: number) => {
      timer = setTimeout(() => {
        void refreshRef.current()
          .catch(() => undefined)
          .finally(() => {
            if (!stopped && attempt < RETRIES) run(attempt + 1, FIRST_DELAY_MS * 2 ** attempt);
          });
      }, delay);
    };
    run(1, Math.max(0, wait) + FIRST_DELAY_MS);
    return () => {
      stopped = true;
      clearTimeout(timer);
    };
  }, [at]);
}
