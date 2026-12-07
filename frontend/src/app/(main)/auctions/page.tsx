"use client";

import LineArt from "@/components/LineArt";
import Link from "next/link";
import DomainBox from "@/components/finale/DomainBox";
import { useState } from "react";
import { CardSkeletons, firstWord } from "@/components/Cards";
import { Rail, RailArchive, type RailItem } from "@/components/rail/Rail";
import AuctionShow from "@/components/casino/AuctionShow";
import { IntroGate } from "@/lib/intro";
import Chip from "@/components/casino/Chip";
import LoadError from "@/components/LoadError";
import PastToggle from "@/components/PastToggle";
import Tabs from "@/components/Tabs";
import { api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { countdown, dateOnly, dateTime, msLeft, won } from "@/lib/format";
import { useLoad, useNow } from "@/lib/hooks";
import { bidBadge } from "@/lib/orders";
import { nextBoundary, useRefreshAt } from "@/lib/schedule";
import type { AuctionDetail, AuctionPage, AuctionStatus, AuctionSummary, MyBidPage } from "@/lib/types";
import "./auctions.css";

type F = "ALL" | "MINE" | Exclude<AuctionStatus, "CLOSED">;

export default function AuctionsPage() {
  const now = useNow();
  const [f, setF] = useState<F>("ALL");
  const [showPast, setShowPast] = useState(false);
  const { profile } = useAuth();
  // 상태를 넘기지 않으면 서버가 등록 순서의 역순(최신순)으로 준다. 화면에서는 순서를 바꾸지 않는다
  const load = () => api<AuctionPage>("/api/auctions?size=40").then((r) => r.items);
  const { data, error, setData } = useLoad(load);
  // 시작이나 마감 시각이 지나면 서버가 바꾼 상태를 다시 읽는다. 화면을 연 시점의 예정이 남지 않게 한다
  useRefreshAt(nextBoundary((data ?? []).map((a) => (a.status === "SCHEDULED" ? a.startsAt : a.status === "OPEN" ? a.endsAt : null)), now), () => load().then(setData));
  // 목록 API에는 현재가가 없어서, 진행 중인 경매만 상세를 읽어 현재가를 보여 준다
  const liveIds = (data ?? []).filter((a) => a.status === "OPEN").slice(0, 8).map((a) => a.auctionId);
  const liveDetails = useLoad(
    () => Promise.all(liveIds.map((id) => api<AuctionDetail>(`/api/auctions/${id}`).catch(() => null))).then((list) => list.filter((d): d is AuctionDetail => !!d)),
    [liveIds.join(",")],
  );
  const prices = { data: Object.fromEntries((liveDetails.data ?? []).map((d) => [d.auctionId, d.highestBid?.amount ?? d.startingPriceAmount])) as Record<number, number> };
  const mine = useLoad(() => (profile ? api<MyBidPage>("/api/me/bids?size=100").then((r) => r.items) : Promise.resolve([])), [profile?.memberId]);
  // 끝난 경매는 진열대에 올리지 않고, 체크했을 때만 아래 지난 경매에 모은다
  const open = (data ?? []).filter((a) => a.status !== "CLOSED");
  const past = (data ?? []).filter((a) => a.status === "CLOSED");
  const match = (x: F, a: AuctionSummary) => x === "ALL" || a.status === x;
  const shown = open.filter((a) => match(f, a));
  const count = (x: F) => (data ? open.filter((a) => match(x, a)).length : undefined);
  const item = (a: AuctionSummary) => railItem(a, now, prices.data[a.auctionId]);

  return (
    <div className="fq-au">
      <IntroGate>{data && liveDetails.data ? <AuctionShow live={liveDetails.data} now={now} listId="#auction-list" /> : <div className="fq-skel" style={{ height: "80vh" }} />}</IntroGate>

      <div id="auction-list" style={{ scrollMarginTop: 20, marginTop: 28 }} />
      <div className="fq-list-bar">
        <Tabs
          label="경매 필터"
          value={f}
          onChange={setF}
          items={[
            { value: "ALL", label: "전체", count: count("ALL") },
            { value: "OPEN", label: "LIVE", count: count("OPEN") },
            { value: "SCHEDULED", label: "예정", count: count("SCHEDULED") },
            ...(profile ? [{ value: "MINE" as const, label: "내 입찰", count: mine.data?.length ?? 0 }] : []),
          ]}
        />
        {f === "MINE" ? null : <PastToggle checked={showPast} onChange={setShowPast} count={data ? past.length : undefined} />}
      </div>

      {error ? (
        <div className="fq-section">
          <LoadError error={error} />
        </div>
      ) : f === "MINE" ? (
        <div className="fq-section" style={{ marginTop: 22 }}>
          {mine.data ? (
            mine.data.length ? (
              <ul className="fq-au-rows">
                {mine.data.map((bid, i) => (
                  <li key={bid.auctionId}>
                    <Link className="fq-au-row" href={`/auctions/detail?id=${bid.auctionId}`} style={{ animationDelay: `${i * 70}ms` }}>
                      <span className="fq-au-lot">{String(i + 1).padStart(2, "0")}</span>
                      <Chip seed={bid.auctionId} top="BID" big={String(i + 1).padStart(2, "0")} size={64} still />
                      <div className="fq-au-main">
                        <span className={`fq-chip ${bidBadge(bid).tone}`}>{bidBadge(bid).label}</span>
                        <h3>{bid.title}</h3>
                        <small>{bid.itemName}</small>
                      </div>
                      <div className="fq-au-price">
                        <small>내 입찰가</small>
                        <b className="fq-num">{won(bid.amount)}</b>
                      </div>
                      <span className="fq-au-go" aria-hidden="true">→</span>
                    </Link>
                  </li>
                ))}
              </ul>
            ) : (
              <p className="fq-muted">참여한 경매가 없어요.</p>
            )
          ) : (
            <CardSkeletons />
          )}
        </div>
      ) : !data ? (
        <div className="fq-skel" style={{ height: 520, marginTop: 22 }} />
      ) : shown.length === 0 ? (
        <div className="fq-card is-pad fq-empty" style={{ marginTop: 22 }}>
          <LineArt kind="chip" />
          <p>해당하는 경매가 없어요.</p>
        </div>
      ) : (
        <Rail key={f} items={shown.map(item)} label="경매 목록" skipTo="#auction-after" />
      )}
      <div id="auction-after" />
      {f !== "MINE" && showPast && past.length ? <RailArchive title="지난 경매" items={past.map(item)} /> : null}
      <DomainBox domain="auction" />
    </div>
  );
}

/** 경매 하나를 진열대 카드로 바꾼다. price는 진행 중인 경매의 현재가다 */
function railItem(a: AuctionSummary, now: number, price?: number): RailItem {
  const urgent = a.status === "OPEN" && msLeft(a.endsAt, now) < 15 * 60_000;
  return {
    key: a.auctionId,
    href: `/auctions/detail?id=${a.auctionId}`,
    seed: a.auctionId + 3,
    word: firstWord(a.itemName),
    kicker: `LOT ${String(a.auctionId).padStart(2, "0")}`,
    imageUrl: a.imageUrl,
    tone: a.status === "OPEN" ? "live" : a.status === "CLOSED" ? "ended" : undefined,
    chips: a.status === "OPEN" ? <span className={`fq-chip is-live${urgent ? " is-urgent" : ""}`}>LIVE</span> : a.status === "SCHEDULED" ? <span className="fq-chip">예정</span> : <span className="fq-chip is-mute">종료</span>,
    title: a.title,
    meta:
      a.status === "OPEN" ? (
        <>
          마감까지 <b className="fq-num">{countdown(a.endsAt, now)}</b> <small>현재가 {won(price ?? a.startingPriceAmount)}</small>
        </>
      ) : a.status === "SCHEDULED" ? (
        <>
          <b className="fq-num">{countdown(a.startsAt, now)}</b> 뒤 시작 <small>시작가 {won(a.startingPriceAmount)}</small>
        </>
      ) : (
        <>{dateOnly(a.endsAt)} 종료</>
      ),
  };
}
