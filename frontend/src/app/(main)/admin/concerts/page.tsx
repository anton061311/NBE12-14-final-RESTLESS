"use client";

import LineArt from "@/components/LineArt";
import { useState } from "react";
import { useRouter } from "next/navigation";
import { OrganizerConcertEditor } from "./detail/view";
import LoadError from "@/components/LoadError";
import { api } from "@/lib/api";
import { dateOnly, dateTime } from "@/lib/format";
import { useLoad } from "@/lib/hooks";
import type { OrganizerConcert, OrganizerConcertPage, OrganizerVenue } from "@/lib/types";
import AdminGate from "../admin-gate";
import { concertStage } from "./status";

export default function AdminConcertsPage() {
  return (
    <AdminGate lead={<>공연을 만들고 예매 오픈, 가격, 회차를 정한 뒤 공개해요. 주최자는 본인 공연만, 관리자는 모든 공연을 봐요.</>}>
      <ConcertWorkspace />
    </AdminGate>
  );
}

function ConcertWorkspace() {
  const [selectedId, setSelectedId] = useState<number | null>(null);
  const router = useRouter();
  if (selectedId) return <OrganizerConcertEditor id={selectedId} onDeleted={() => setSelectedId(null)} />;
  return <><div className="fq-row"><button type="button" className="fq-btn is-grad" onClick={() => router.push("/admin/concerts/new")}>공연 만들기</button></div><MyConcerts onSelect={setSelectedId} /></>;
}

function MyConcerts({ onSelect }: { onSelect: (id: number) => void }) {
  const { data, error } = useLoad(() => api<OrganizerConcertPage>("/api/organizer/concerts?size=100"));
  return (
    <section className="fq-section fq-admin-list" style={{ marginTop: 22 }}>
      <span className="fq-eyebrow">내 공연</span>
      {error ? (
        <LoadError error={error} backHref="/admin" />
      ) : !data ? (
        <div className="fq-skel" style={{ height: 200 }} />
      ) : data.content.length === 0 ? (
        <div className="fq-card is-pad fq-empty">
          <LineArt kind="ticket" />
          <p>아직 만든 공연이 없어요.</p>
        </div>
      ) : (
        <ul className="fq-orders" style={{ marginTop: 12 }}>
          {data.content.map((c) => {
            const s = concertStage(c);
            return (
              <li key={c.concertId} className="fq-card fq-order">
                <div className="fq-order-b">
                  <div className="fq-row">
                    <span className={`fq-chip ${s.tone}`}>{s.label}</span>
                  </div>
                  <h3>{c.title}</h3>
                  <small>
                    #{c.concertId}, {c.venueName}, {c.periodStartDate && c.periodEndDate ? `${dateOnly(c.periodStartDate)} ~ ${dateOnly(c.periodEndDate)}` : "기간 미정"}, 만든 날 {dateTime(c.createdAt)}
                  </small>
                </div>
                <div className="fq-order-r">
                  <button type="button" className="fq-btn is-ghost is-sm" onClick={() => onSelect(c.concertId)}>관리</button>
                </div>
              </li>
            );
          })}
        </ul>
      )}
    </section>
  );
}
