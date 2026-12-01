"use client";

import LineArt from "@/components/LineArt";
import { useState } from "react";
import { CardSkeletons, FanMeetingCard } from "@/components/Cards";
import DomainBox from "@/components/finale/DomainBox";
import LoadError from "@/components/LoadError";
import PastToggle from "@/components/PastToggle";
import Tabs from "@/components/Tabs";
import { api } from "@/lib/api";
import { useLoad, useNow } from "@/lib/hooks";
import { nextBoundary, useRefreshAt } from "@/lib/schedule";
import type { FanMeetingPage, FanMeetingStatus } from "@/lib/types";
import LotteryShow from "@/components/lottery/LotteryShow";
import { IntroGate } from "@/lib/intro";

type F = "ALL" | "OPEN" | "SCHEDULED";
/** 응모가 끝난 상태. 목록에서는 지난 팬미팅으로 다룬다 */
const ENDED: FanMeetingStatus[] = ["CLOSED", "DRAWING", "PAYMENT_IN_PROGRESS", "RECRUITMENT_COMPLETED"];

export default function FanMeetingsPage() {
  const [f, setF] = useState<F>("ALL");
  const [showPast, setShowPast] = useState(false);
  // 서버가 등록 순서의 역순(최신순)으로 준다. 화면에서는 순서를 바꾸지 않고, 취소된 행사만 뺀다
  const load = () => api<FanMeetingPage>("/api/fan-meetings?size=100").then((r) => r.items.filter((m) => m.status !== "CANCELLED"));
  const { data, error, setData } = useLoad(load);
  // 응모 시작이나 마감 시각이 지나면 서버가 바꾼 상태를 다시 읽는다. 게릴라 오픈은 시각을 모르니 제외된다
  const now = useNow(5_000);
  useRefreshAt(nextBoundary((data ?? []).map((m) => (m.status === "SCHEDULED" ? m.entryOpensAt : m.status === "OPEN" ? m.entryClosesAt : null)), now), () => load().then(setData));
  const all = data ?? [];
  const isPast = (s: FanMeetingStatus) => ENDED.includes(s);
  // 지난 팬미팅은 전체 탭에서만, 체크했을 때 같은 최신순 자리에 어둡게 섞여 보인다
  const match = (x: F, s: FanMeetingStatus) => (isPast(s) ? showPast && x === "ALL" : x === "ALL" || s === x);
  const list = all.filter((m) => match(f, m.status));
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
        <PastToggle checked={showPast} onChange={setShowPast} count={data ? all.filter((m) => isPast(m.status)).length : undefined} />
      </div>
      <div className="fq-section" style={{ marginTop: 22 }}>
        {error ? (
          <LoadError error={error} />
        ) : !data ? (
          <CardSkeletons />
        ) : list.length === 0 ? (
          <div className="fq-card is-pad fq-empty"><LineArt kind="card" /><p>해당하는 팬미팅이 없어요.</p></div>
        ) : (
          <div className="fq-grid">{list.map((m) => <FanMeetingCard key={m.eventId} f={m} past={isPast(m.status)} />)}</div>
        )}
      </div>
      <DomainBox domain="fanmeeting" />
    </>
  );
}
