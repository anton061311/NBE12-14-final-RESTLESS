"use client";

import LineArt from "@/components/LineArt";
import { useState } from "react";
import { FM_STATUS, firstWord } from "@/components/Cards";
import { Rail, RailArchive, type RailItem } from "@/components/rail/Rail";
import DomainBox from "@/components/finale/DomainBox";
import LoadError from "@/components/LoadError";
import PastToggle from "@/components/PastToggle";
import Tabs from "@/components/Tabs";
import { api } from "@/lib/api";
import { countdown, dateTime, won } from "@/lib/format";
import { useLoad, useNow } from "@/lib/hooks";
import { nextBoundary, useRefreshAt } from "@/lib/schedule";
import type { FanMeetingPage, FanMeetingStatus, FanMeetingSummary } from "@/lib/types";
import LotteryShow from "@/components/lottery/LotteryShow";
import { IntroGate } from "@/lib/intro";

type F = "ALL" | "OPEN" | "SCHEDULED";
/** 응모가 끝난 상태. 목록에서는 지난 팬미팅으로 다룬다 */
const ENDED: FanMeetingStatus[] = ["CLOSED", "DRAWING", "PAYMENT_IN_PROGRESS", "RECRUITMENT_COMPLETED"];

/** 팬미팅 하나를 진열대 카드로 바꾼다 */
function railItem(m: FanMeetingSummary, now: number): RailItem {
  const s = FM_STATUS[m.status] ?? { label: m.status, tone: "" };
  const prize = `당첨 ${m.winnerLimit}명, ${m.feeAmount ? won(m.feeAmount) : "무료"}`;
  return {
    key: m.eventId,
    href: `/fan-meetings/detail?id=${m.eventId}`,
    seed: m.eventId + 4,
    word: firstWord(m.title),
    kicker: "FAN MEETING",
    imageUrl: m.imageUrl,
    tone: m.status === "OPEN" ? "live" : ENDED.includes(m.status) ? "ended" : undefined,
    chips: (
      <>
        <span className={`fq-chip ${s.tone}`}>{s.label}</span>
        {m.status === "SCHEDULED" && m.entryOpensAt === null ? <span className="fq-chip is-warn">게릴라, 곧 공개</span> : null}
      </>
    ),
    title: m.title,
    meta:
      m.status === "OPEN" && m.entryClosesAt ? (
        <>
          응모 마감까지 <b className="fq-num">{countdown(m.entryClosesAt, now)}</b> <small>{prize}</small>
        </>
      ) : m.status === "SCHEDULED" && m.entryOpensAt ? (
        <>
          <b className="fq-num">{countdown(m.entryOpensAt, now)}</b> 뒤 응모 시작 <small>{dateTime(m.entryOpensAt)}</small>
        </>
      ) : (
        <>{prize}</>
      ),
  };
}

export default function FanMeetingsPage() {
  const [f, setF] = useState<F>("ALL");
  const [showPast, setShowPast] = useState(false);
  // 서버가 등록 순서의 역순(최신순)으로 준다. 화면에서는 순서를 바꾸지 않고, 취소된 행사만 뺀다
  const load = () => api<FanMeetingPage>("/api/fan-meetings?size=100").then((r) => r.items.filter((m) => m.status !== "CANCELLED"));
  const { data, error, setData } = useLoad(load);
  // 응모 시작이나 마감 시각이 지나면 서버가 바꾼 상태를 다시 읽는다. 게릴라 오픈은 시각을 모르니 제외된다
  const now = useNow();
  useRefreshAt(nextBoundary((data ?? []).map((m) => (m.status === "SCHEDULED" ? m.entryOpensAt : m.status === "OPEN" ? m.entryClosesAt : null)), now), () => load().then(setData));
  const all = data ?? [];
  const isPast = (s: FanMeetingStatus) => ENDED.includes(s);
  // 응모가 끝난 팬미팅은 진열대에 올리지 않고, 체크했을 때만 아래 지난 팬미팅에 모은다
  const match = (x: F, s: FanMeetingStatus) => !isPast(s) && (x === "ALL" || s === x);
  const list = all.filter((m) => match(f, m.status));
  const past = all.filter((m) => isPast(m.status));
  const count = (x: F) => (data ? all.filter((m) => match(x, m.status)).length : undefined);
  return (
    <>
      <IntroGate><LotteryShow skipTo="#fm-list" /></IntroGate>
      <div id="fm-list" style={{ scrollMarginTop: 20, marginTop: 28 }} />
      <p className="fq-lead">응모한 팬 중에서 추첨으로 참가자를 정해요. 당첨되면 결제 기한 안에 결제해 주세요.</p>
      <div className="fq-list-bar">
        <Tabs
          label="팬미팅 필터"
          value={f}
          onChange={setF}
          items={[
            { value: "ALL", label: "전체", count: count("ALL") },
            { value: "OPEN", label: "응모 중", count: count("OPEN") },
            { value: "SCHEDULED", label: "응모 예정", count: count("SCHEDULED") },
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
          <p>해당하는 팬미팅이 없어요.</p>
        </div>
      ) : (
        <Rail key={f} items={list.map((m) => railItem(m, now))} label="팬미팅 목록" skipTo="#fm-after" />
      )}
      <div id="fm-after" />
      {showPast && past.length ? <RailArchive title="지난 팬미팅" items={past.map((m) => railItem(m, now))} /> : null}
      <DomainBox domain="fanmeeting" />
    </>
  );
}
