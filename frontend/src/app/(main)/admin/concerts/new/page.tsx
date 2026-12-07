"use client";

import { useState } from "react";
import AdminGate from "../../admin-gate";
import { CreateConcert } from "../create-view";
import { OrganizerConcertEditor } from "../detail/view";

export default function NewConcertPage() {
  const [concertId, setConcertId] = useState<number | null>(null);
  return (
    <AdminGate lead={<>공연 정보와 좌석 배치를 설정하고, 같은 화면에서 가격과 회차를 이어서 관리해요.</>}>
      {concertId === null ? (
        <>
          <CreateConcert onCreated={setConcertId}>
            <section className="fq-concert-manage-section">
              <span className="fq-eyebrow">구역별 가격</span>
              <p className="fq-hint">공연 정보를 저장하면 선택한 좌석 배치의 구역별 가격을 설정할 수 있어요.</p>
            </section>
            <section className="fq-concert-manage-section">
              <span className="fq-eyebrow">공연 회차</span>
              <p className="fq-hint">공연 정보를 저장하면 이 화면에서 회차와 예매 일정을 등록할 수 있어요.</p>
            </section>
          </CreateConcert>
        </>
      ) : (
        <OrganizerConcertEditor id={concertId} />
      )}
    </AdminGate>
  );
}
