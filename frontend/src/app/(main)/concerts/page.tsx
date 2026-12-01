"use client";

import DomainBox from "@/components/finale/DomainBox";
import { useState } from "react";
import { CardSkeletons, ConcertCard } from "@/components/Cards";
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

type F = "ALL" | "ON_SALE" | "UPCOMING" | "ENDED";

export default function ConcertsPage() {
  const [f, setF] = useState<F>("ALL");
  const now = useNow();
  const load = () => api<ConcertPage>("/api/concerts?size=40").then((r) => r.content);
  const { data, error, setData } = useLoad(load);
  // 예매 오픈과 마감은 시각으로 바로 바꾸고, 그 뒤 서버 판매 상태를 다시 읽는다
  const sale = (c: ConcertDetail) => concertSale(c, now);
  useRefreshAt(nextBoundary((data ?? []).flatMap((c) => (c.saleStatus === "ENDED" ? [] : [c.saleStatus === "UPCOMING" ? c.bookingOpensAt : c.bookingClosesAt])), now), () => load().then(setData));
  // 연출에 세울 대표 공연: 예매 중인 공연이 있으면 그 공연, 없으면 첫 공연
  const star = data?.find((c) => sale(c) === "ON_SALE") ?? data?.[0];
  const perfs = useLoad<PerformanceInfo[]>(() => (star ? api<PerformanceInfo[]>(`/api/concerts/${star.concertId}/performances`) : Promise.resolve([])), [star?.concertId]);
  const starList = [...(perfs.data ?? [])].sort((a, b) => +new Date(a.startsAt) - +new Date(b.startsAt));
  const starName = star ? splitTitle(star.title) : null;
  const list = (data ?? []).filter((c) => f === "ALL" || sale(c) === f);
  const count = (x: Exclude<F, "ALL">) => data?.filter((c) => sale(c) === x).length;
  return (
    <>
      <IntroGate><ConcertShow seed={star?.concertId ?? 1} name={starName} onSale={!!star && sale(star) === "ON_SALE"} list={starList} skipTo="#concert-list" /></IntroGate>
      <div id="concert-list" style={{ scrollMarginTop: 20 }} />
      <p className="fq-lead">좌석을 직접 골라 예매하는 지정석 공연이에요.</p>
      <Tabs
        label="공연 필터"
        value={f}
        onChange={setF}
        items={[
          { value: "ALL", label: "전체", count: data?.length },
          { value: "ON_SALE", label: "예매 중", count: count("ON_SALE") },
          { value: "UPCOMING", label: "예매 예정", count: count("UPCOMING") },
          { value: "ENDED", label: "예매 종료", count: count("ENDED") },
        ]}
      />
      <div className="fq-section" style={{ marginTop: 22 }}>
        {error ? <LoadError error={error} /> : data ? <div className="fq-grid">{list.map((c) => <ConcertCard key={c.concertId} c={c} />)}</div> : <CardSkeletons />}
      </div>
      <DomainBox domain="concert" />
    </>
  );
}
