"use client";

import Link from "next/link";
import { countdown, dateTime, msLeft, won } from "@/lib/format";
import { useNow } from "@/lib/hooks";
import { dropSale, type SaleState } from "@/lib/schedule";
import type { AuctionSummary, DropItem } from "@/lib/types";

import Poster from "./Poster";
import "./Cards.css";

export const firstWord = (t: string) => t.replace(/[‘’'"]/g, "").split(/\s+/)[0];

export function DropStatusChip({ item, now }: { item: DropItem; now: number }) {
  const sale = dropSale(item, now);
  if (sale === "ON_SALE") return <span className="fq-chip is-live">판매 중</span>;
  if (sale === "UPCOMING") return <span className="fq-chip">오픈 {countdown(item.opensAt, now)}</span>;
  if (item.saleStatus === "SOLD_OUT") return <span className="fq-chip is-mute">품절</span>;
  return <span className="fq-chip is-mute">판매 종료</span>;
}

export function DropCard({ item }: { item: DropItem }) {
  const now = useNow();
  return (
    <Link href={`/drops/detail?id=${item.dropId}`} className="fq-card fq-ccard">
      <Poster seed={item.dropId + 1} word={firstWord(item.title)} kicker={`DROP #${String(item.dropId).padStart(3, "0")}`} imageUrl={item.imageUrl} ratio="1 / 1" />
      <div className="fq-ccard-b">
        <DropStatusChip item={item} now={now} />
        <h3>{item.title}</h3>
        <p className="fq-muted">{dateTime(item.opensAt)} 오픈</p>
      </div>
    </Link>
  );
}

export function AuctionStatusChip({ a, now }: { a: { status: string; startsAt: string; endsAt: string }; now: number }) {
  if (a.status === "OPEN") {
    const left = msLeft(a.endsAt, now);
    return <span className={`fq-chip is-live${left < 15 * 60_000 ? " is-urgent" : ""}`}>LIVE {countdown(a.endsAt, now)}</span>;
  }
  if (a.status === "SCHEDULED") return <span className="fq-chip">시작까지 {countdown(a.startsAt, now)}</span>;
  return <span className="fq-chip is-mute">종료</span>;
}

export function AuctionCard({ a }: { a: AuctionSummary }) {
  const now = useNow();
  return (
    <Link href={`/auctions/detail?id=${a.auctionId}`} className="fq-card fq-ccard">
      <Poster seed={a.auctionId + 3} word={a.itemName} kicker={`LOT ${String(a.auctionId).padStart(2, "0")}`} ratio="4 / 3" />
      <div className="fq-ccard-b">
        <AuctionStatusChip a={a} now={now} />
        <h3>{a.title}</h3>
        <p className="fq-muted">
          시작가 <b className="fq-num">{won(a.startingPriceAmount)}</b>
        </p>
      </div>
    </Link>
  );
}

export const CONCERT_SALE: Record<SaleState, { label: string; kicker: string; tone: string }> = {
  ON_SALE: { label: "예매 중", kicker: "ON SALE", tone: " is-mint" },
  UPCOMING: { label: "예매 예정", kicker: "COMING SOON", tone: "" },
  ENDED: { label: "예매 종료", kicker: "CLOSED", tone: " is-mute" },
};
export const FM_STATUS: Record<string, { label: string; tone: string }> = {
  SCHEDULED: { label: "응모 예정", tone: "" },
  CANCELLED: { label: "취소됨", tone: "is-mute" },
  OPEN: { label: "응모 중", tone: "is-live" },
  CLOSED: { label: "응모 마감", tone: "is-mute" },
  DRAWING: { label: "추첨 중", tone: "is-warn" },
  PAYMENT_IN_PROGRESS: { label: "당첨자 결제 중", tone: "is-mint" },
  RECRUITMENT_COMPLETED: { label: "모집 완료", tone: "is-mute" },
};

export function CardSkeletons({ n = 4 }: { n?: number }) {
  return (
    <div className="fq-grid">
      {Array.from({ length: n }, (_, i) => (
        <div key={i} className="fq-skel" style={{ height: 360 }} />
      ))}
    </div>
  );
}
