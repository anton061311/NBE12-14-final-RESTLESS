"use client";

import { useState } from "react";
import LineArt from "@/components/LineArt";
import LoadError from "@/components/LoadError";
import { api } from "@/lib/api";
import { useLoad } from "@/lib/hooks";
import type { PaymentOperationReview, PaymentOperationReviewPage } from "@/lib/types";
import AdminGate from "../admin-gate";
import "./reviews.css";

const DOMAIN_LABELS: Record<PaymentOperationReview["payableType"], string> = {
  TICKET: "티켓팅", DROP: "드롭", FAN_MEETING: "팬미팅", CREDIT_CHARGE: "크레딧 충전",
};
const formatTime = (value: string | null) => value ? new Intl.DateTimeFormat("ko-KR", {
  dateStyle: "medium", timeStyle: "short", timeZone: "Asia/Seoul",
}).format(new Date(value)) : "기록 없음";

const EXAMPLE_REVIEWS: PaymentOperationReviewPage = {
  page: 0, size: 20, totalElements: 4,
  items: [
    { paymentId: 9001, payableType: "TICKET", payableId: 701, status: "UNKNOWN", approvalStartedAt: "2026-12-03T00:00:00Z", unknownSinceAt: "2026-12-03T00:01:00Z", registeredAt: "2026-12-03T00:06:00Z" },
    { paymentId: 9002, payableType: "DROP", payableId: 702, status: "PROCESSING", approvalStartedAt: "2026-12-03T00:02:00Z", unknownSinceAt: null, registeredAt: "2026-12-03T00:07:00Z" },
    { paymentId: 9003, payableType: "FAN_MEETING", payableId: 703, status: "UNKNOWN", approvalStartedAt: "2026-12-03T00:03:00Z", unknownSinceAt: "2026-12-03T00:04:00Z", registeredAt: "2026-12-03T00:09:00Z" },
    { paymentId: 9004, payableType: "CREDIT_CHARGE", payableId: 704, status: "PROCESSING", approvalStartedAt: null, unknownSinceAt: null, registeredAt: "2026-12-03T00:10:00Z" },
  ],
};

export default function PaymentReviewsPage() {
  const [page, setPage] = useState(0);
  const [example, setExample] = useState(false);
  return (
    <AdminGate adminOnly lead="승인 결과 처리가 지연된 결제를 확인해요. 관리자만 볼 수 있어요.">
      {process.env.NODE_ENV !== "production" ? (
        <div className="payment-review-example">
          <button type="button" className="fq-btn is-ghost" onClick={() => { setPage(0); setExample(value => !value); }}>
            {example ? "실제 목록 보기" : "예시 보기"}
          </button>
          {example ? <p role="status" className="fq-muted">예시 데이터입니다. 실제 결제나 알림을 생성하지 않아요.</p> : null}
        </div>
      ) : null}
      <Reviews key={`${example}-${page}`} page={page} onPageChange={setPage} example={example} />
    </AdminGate>
  );
}

function Reviews({ page, onPageChange, example }: { page: number; onPageChange: (page: number) => void; example: boolean }) {
  const result = useLoad(() => example ? Promise.resolve(EXAMPLE_REVIEWS) : api<PaymentOperationReviewPage>(`/api/admin/payments/operation-reviews?page=${page}&size=20`));
  const data = result.data;
  return (
    <section className="payment-reviews" aria-labelledby="payment-review-title" aria-busy={result.loading}>
      <div className="payment-review-heading">
        <div><h1 id="payment-review-title">결제 운영 확인</h1><p className="fq-muted">미해결 결제를 등록 시각이 오래된 순으로 보여줘요.</p></div>
        <button type="button" className="fq-btn is-ghost" disabled={result.loading || example} onClick={() => { void result.reload().catch(() => {}); }}>새로고침</button>
      </div>
      <p className="fq-muted payment-review-note">자동 재확인은 계속 진행돼요. 처리 지연이 해소되면 목록에서 제외되지만, 보상 취소나 자원 정리까지 완료됐다는 뜻은 아니에요.</p>
      {result.loading ? <p role="status" className="fq-muted">결제 목록을 불러오는 중이에요…</p> : result.error ? (
        <LoadError error={result.error} backHref="/admin" />
      ) : data ? (
        <>
          <p role="status" className="fq-muted">미해결 {data.totalElements.toLocaleString("ko-KR")}건 · 시각은 한국 표준시(KST)</p>
          {data.items.length === 0 ? (
            <div className="fq-card is-pad fq-empty">
              <LineArt kind="card" />
              <h2>{page === 0 ? "확인이 필요한 결제가 없어요" : "이 페이지에 남은 결제가 없어요"}</h2>
              <p className="fq-muted">알림 이후 처리가 완료된 결제는 목록에 표시되지 않아요.</p>
              {page > 0 ? <button type="button" className="fq-btn is-ghost" onClick={() => onPageChange(0)}>첫 페이지로</button> : null}
            </div>
          ) : (
            <ul className="payment-review-list">
              {data.items.map(item => (
                <li key={item.paymentId} className="fq-card is-pad">
                  <div className="payment-review-heading">
                    <h2>결제 #{item.paymentId}</h2>
                    <span className="fq-chip">{item.status === "UNKNOWN" ? "결과 모름" : "승인 처리 지연"}</span>
                  </div>
                  <dl className="payment-review-details">
                    <div><dt>도메인 · 대상 번호</dt><dd>{DOMAIN_LABELS[item.payableType]} · #{item.payableId}</dd></div>
                    <div><dt>운영 확인 등록</dt><dd>{formatTime(item.registeredAt)}</dd></div>
                    <div><dt>승인 시작</dt><dd>{formatTime(item.approvalStartedAt)}</dd></div>
                    <div><dt>결과 모름 시작</dt><dd>{formatTime(item.unknownSinceAt)}</dd></div>
                  </dl>
                </li>
              ))}
            </ul>
          )}
          <nav className="payment-review-pagination" aria-label="결제 목록 페이지">
            <button type="button" className="fq-btn is-ghost" disabled={page === 0} onClick={() => onPageChange(page - 1)}>이전</button>
            <span aria-current="page">{page + 1}페이지</span>
            <button type="button" className="fq-btn is-ghost" disabled={(page + 1) * data.size >= data.totalElements} onClick={() => onPageChange(page + 1)}>다음</button>
          </nav>
        </>
      ) : null}
    </section>
  );
}
