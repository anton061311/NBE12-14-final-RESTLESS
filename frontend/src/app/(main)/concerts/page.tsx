"use client";

import DomainBox from "@/components/finale/DomainBox";
import LineArt from "@/components/LineArt";
import { useState } from "react";
import { CONCERT_SALE } from "@/components/Cards";
import { Rail, RailArchive, type RailItem } from "@/components/rail/Rail";
import PastToggle from "@/components/PastToggle";
import Tabs from "@/components/Tabs";
import LoadError from "@/components/LoadError";
import { api } from "@/lib/api";
import { countdown, dateOnly, dateTime } from "@/lib/format";
import { useLoad, useNow } from "@/lib/hooks";
import { concertSale, nextBoundary, useRefreshAt } from "@/lib/schedule";
import type { ConcertDetail, ConcertPage, PerformanceInfo } from "@/lib/types";
import ConcertShow from "./ConcertShow";
import { IntroGate } from "@/lib/intro";

/** 제목에서 크게 쓸 이름과 나머지를 나눈다. 앞의 [표시]는 뺀다 */
function splitTitle(title: string) {
  const clean = title.replace(/^\[[^\]]*\]\s*/, "");
  const [head, ...rest] = clean.split(/\s+/);
  return { head: head || title, rest: rest.join(" ") };
}

type F = "ALL" | "ON_SALE" | "UPCOMING";

/** 공연 하나를 진열대 카드로 바꾼다 */
function railItem(c: ConcertDetail, now: number): RailItem {
  const s = concertSale(c, now);
  return {
    key: c.concertId,
    href: `/concerts/detail?id=${c.concertId}`,
    seed: c.concertId,
    word: splitTitle(c.title).head,
    kicker: CONCERT_SALE[s].kicker,
    imageUrl: c.imageUrl,
    tone: s === "ON_SALE" ? "live" : s === "ENDED" ? "ended" : undefined,
    chips: <span className={`fq-chip${s === "ON_SALE" ? " is-live" : CONCERT_SALE[s].tone}`}>{CONCERT_SALE[s].label}</span>,
    title: c.title,
    meta:
      s === "ON_SALE" && c.bookingClosesAt ? (
        <>
          예매 마감까지 <b className="fq-num">{countdown(c.bookingClosesAt, now)}</b>
        </>
      ) : s === "UPCOMING" && c.bookingOpensAt ? (
        <>
          <b className="fq-num">{countdown(c.bookingOpensAt, now)}</b> 뒤 예매 오픈 <small>{dateTime(c.bookingOpensAt)}</small>
        </>
      ) : s === "ENDED" ? (
        <>{c.bookingClosesAt ? `${dateOnly(c.bookingClosesAt)} 예매 종료` : "예매 종료"}</>
      ) : (
        <>예매 일정 준비 중</>
      ),
  };
}

export default function ConcertsPage() {
  const [f, setF] = useState<F>("ALL");
  const [showPast, setShowPast] = useState(false);
  const now = useNow();
  // 서버가 등록일 최신순으로 준다. 화면에서는 순서를 바꾸지 않는다
  const load = () => api<ConcertPage>("/api/concerts?size=40").then((r) => r.content);
  const { data, error, setData } = useLoad(load);
  // 예매 오픈과 마감은 시각으로 바로 바꾸고, 그 뒤 서버 판매 상태를 다시 읽는다
  const sale = (c: ConcertDetail) => concertSale(c, now);
  useRefreshAt(nextBoundary((data ?? []).flatMap((c) => (c.saleStatus === "ENDED" ? [] : [c.saleStatus === "UPCOMING" ? c.bookingOpensAt : c.bookingClosesAt])), now), () => load().then(setData));
  const isPast = (c: ConcertDetail) => sale(c) === "ENDED";
  const live = (data ?? []).filter((c) => !isPast(c));
  const past = (data ?? []).filter(isPast);
  // 연출에 세울 대표 공연: 예매 중인 공연이 있으면 그 공연, 없으면 끝나지 않은 첫 공연
  const star = live.find((c) => sale(c) === "ON_SALE") ?? live[0];
  const perfs = useLoad<PerformanceInfo[]>(() => (star ? api<PerformanceInfo[]>(`/api/concerts/${star.concertId}/performances`) : Promise.resolve([])), [star?.concertId]);
  const starList = [...(perfs.data ?? [])].sort((a, b) => +new Date(a.startsAt) - +new Date(b.startsAt));
  const starName = star ? splitTitle(star.title) : null;
  const match = (x: F, c: ConcertDetail) => x === "ALL" || sale(c) === x;
  // 예매가 끝난 공연은 진열대에 올리지 않고, 체크했을 때만 아래 지난 공연에 모은다
  const list = live.filter((c) => match(f, c));
  const count = (x: F) => (data ? live.filter((c) => match(x, c)).length : undefined);
  return (
    <>
      <IntroGate><ConcertShow seed={star?.concertId ?? 1} name={starName} onSale={!!star && sale(star) === "ON_SALE"} list={starList} skipTo="#concert-list" /></IntroGate>
      <div id="concert-list" style={{ scrollMarginTop: 20 }} />
      <p className="fq-lead">좌석을 직접 골라 예매하는 지정석 공연이에요.</p>
      <div className="fq-list-bar">
        <Tabs
          label="공연 필터"
          value={f}
          onChange={setF}
          items={[
            { value: "ALL", label: "전체", count: count("ALL") },
            { value: "ON_SALE", label: "예매 중", count: count("ON_SALE") },
            { value: "UPCOMING", label: "예매 예정", count: count("UPCOMING") },
          ]}
        />
        <PastToggle checked={showPast} onChange={setShowPast} count={data ? past.length : undefined} />
      </div>
      {error ? (
        <div className="fq-section">
          <LoadError error={error} />
        </div>
      ) : !data ? (
        <div className="fq-skel" style={{ height: 520, marginTop: 22 }} />
      ) : list.length === 0 ? (
        <div className="fq-card is-pad fq-empty" style={{ marginTop: 22 }}>
          <LineArt kind="card" />
          <p>해당하는 공연이 없어요.</p>
        </div>
      ) : (
        <Rail key={f} items={list.map((c) => railItem(c, now))} label="공연 목록" skipTo="#concert-after" />
      )}
      <div id="concert-after" />
      {showPast && past.length ? <RailArchive title="지난 공연" items={past.map((c) => railItem(c, now))} /> : null}
      <DomainBox domain="concert" />
    </>
  );
}
