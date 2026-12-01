"use client";

import DomainBox from "@/components/finale/DomainBox";
import LineArt from "@/components/LineArt";
import { useState } from "react";
import { CardSkeletons, ConcertCard } from "@/components/Cards";
import PastToggle from "@/components/PastToggle";
import Tabs from "@/components/Tabs";
import LoadError from "@/components/LoadError";
import { api } from "@/lib/api";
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

/** 공연 기간 마지막 날이 오늘(이 기기 날짜)보다 앞이면 지난 공연이다 */
function isPast(c: ConcertDetail, today: string) {
  return !!c.periodEndDate && c.periodEndDate < today;
}
/** 이 기기 기준 오늘 날짜 (YYYY-MM-DD) */
function localToday() {
  const d = new Date();
  return `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}-${String(d.getDate()).padStart(2, "0")}`;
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
  const today = localToday();
  const live = (data ?? []).filter((c) => !isPast(c, today));
  const past = (data ?? []).filter((c) => isPast(c, today));
  // 연출에 세울 대표 공연: 예매 중인 공연이 있으면 그 공연, 없으면 끝나지 않은 첫 공연
  const star = live.find((c) => sale(c) === "ON_SALE") ?? live[0] ?? data?.[0];
  const perfs = useLoad<PerformanceInfo[]>(() => (star ? api<PerformanceInfo[]>(`/api/concerts/${star.concertId}/performances`) : Promise.resolve([])), [star?.concertId]);
  const starList = [...(perfs.data ?? [])].sort((a, b) => +new Date(a.startsAt) - +new Date(b.startsAt));
  const starName = star ? splitTitle(star.title) : null;
  const match = (x: F, c: ConcertDetail) => x === "ALL" || sale(c) === x;
  // 지난 공연은 전체 탭에서만, 체크했을 때 같은 최신순 자리에 어둡게 섞여 보인다
  const list = (data ?? []).filter((c) => (isPast(c, today) ? showPast && f === "ALL" : match(f, c)));
  const count = (x: F) => (data ? live.filter((c) => match(x, c)).length + (x === "ALL" && showPast ? past.length : 0) : undefined);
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
      <div className="fq-section" style={{ marginTop: 22 }}>
        {error ? (
          <LoadError error={error} />
        ) : !data ? (
          <CardSkeletons />
        ) : list.length === 0 ? (
          <div className="fq-card is-pad fq-empty"><LineArt kind="card" /><p>해당하는 공연이 없어요.</p></div>
        ) : (
          <div className="fq-grid">{list.map((c) => <ConcertCard key={c.concertId} c={c} past={isPast(c, today)} />)}</div>
        )}
      </div>
      <DomainBox domain="concert" />
    </>
  );
}
