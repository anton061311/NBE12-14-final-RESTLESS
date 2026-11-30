"use client";

import Link from "next/link";
import { useCallback, useState } from "react";
import { ApiError, api } from "@/lib/api";
import { useToast } from "@/components/Toast";
import { useLoad } from "@/lib/hooks";
import { won } from "@/lib/format";
import type { CreditChargeHistory, WalletView } from "@/lib/types";

const newKey = () => crypto.randomUUID();

export default function HistoryView() {
  const [page, setPage] = useState(0);
  const [busyId, setBusyId] = useState<number | null>(null);
  const [refundKeys, setRefundKeys] = useState<Record<number, string>>({});
  const toast = useToast();
  const wallet = useLoad(() => api<WalletView>("/api/me/wallet"));
  const load = useCallback(() => api<CreditChargeHistory>(`/api/me/credit-charges?page=${page}&size=20`), [page]);
  const history = useLoad(load, [page]);

  const refund = async (item: CreditChargeHistory["items"][number]) => {
    if (busyId !== null || !item.refundable) return;
    if (!window.confirm(`${won(item.amount)} 충전을 환불할까요? 환불이 진행되면 해당 크레딧을 사용할 수 없어요.`)) return;
    const key = refundKeys[item.chargeId] ?? newKey();
    setRefundKeys((old) => ({ ...old, [item.chargeId]: key }));
    setBusyId(item.chargeId);
    try {
      const result = await api<{ status: string }>(`/api/payments/${item.paymentId}/refunds`, {
        method: "POST", idempotent: key, body: { reason: "사용자 요청" },
      });
      toast(result.status === "COMPLETED" ? "환불이 완료됐어요." : "환불 처리 중이에요. 결과를 확인하고 있어요.",
        result.status === "COMPLETED" ? "ok" : "info");
    } catch (e) {
      const err = e as ApiError;
      if (err.code === "PAYMENT_REFUND_REJECTED") setRefundKeys((old) => ({ ...old, [item.chargeId]: newKey() }));
      if (!err.isUnavailable && !["PAYMENT_REFUND_REJECTED", "PAYMENT_REFUND_IN_PROGRESS"].includes(err.code)) {
        setRefundKeys((old) => ({ ...old, [item.chargeId]: newKey() }));
      }
      const reason = String(err.details?.reason ?? "");
      toast(err.code === "PAYMENT_REFUND_REJECTED" ? "PG가 환불을 거절했어요. 크레딧은 복구됐습니다. 다시 시도할 수 있어요."
        : reason === "CREDIT_ALREADY_USED" ? "크레딧을 사용했거나 입찰에 묶여 있어 환불할 수 없어요."
          : reason === "CHARGE_NOT_REFUNDABLE" ? "이 충전은 환불할 수 없는 상태예요. 내역을 새로고침했어요."
          : err.code === "PAYMENT_REFUND_IN_PROGRESS" ? "다른 환불 요청을 처리 중이에요. 잠시 후 내역을 새로고침해 주세요."
            : err.code === "PAYMENT_ALREADY_REFUNDED" ? "이미 환불된 결제예요. 구매 내역을 새로고침했어요."
              : err.code === "PAYMENT_NOT_REFUNDABLE" ? "현재 결제 상태에서는 환불할 수 없어요. 구매 내역을 새로고침했어요."
              : err.isUnavailable ? "응답을 확인하지 못했어요. 같은 요청으로 다시 확인할 수 있어요."
                : err.message, "err");
      // A lost response keeps the key so retry replays without another PG cancellation.
    } finally {
      setBusyId(null);
      void history.reload().catch(() => undefined);
      void wallet.reload().catch(() => undefined);
    }
  };

  const statusLabel = (status: string) => ({ PAID: "결제 완료", REFUND_PENDING: "환불 처리 중", REFUNDED: "환불 완료" })[status] ?? status;
  const reasonLabel = (reason: string | null) => ({
    CREDIT_ALREADY_USED: "크레딧을 사용했거나 입찰에 묶여 있어 환불할 수 없어요",
    REFUND_IN_PROGRESS: "환불 처리 중이에요",
    ALREADY_REFUNDED: "이미 환불된 충전이에요",
  } as Record<string, string>)[reason ?? ""] ?? "";

  return <div className="fq-pay">
    <Link href="/me/credits" className="fq-back">← 크레딧</Link>
    <section className="fq-card is-pad" style={{ maxWidth: 760, margin: "0 auto" }}>
      <span className="fq-eyebrow">충전과 환불</span><h2>구매 내역</h2>
      <p className="fq-muted">사용 가능 크레딧 {wallet.data ? won(wallet.data.availableAmount) : "불러오는 중…"}</p>
      {history.loading && !history.data ? <div className="fq-skel" style={{ height: 180 }} /> : null}
      {history.error ? <div role="alert" className="fq-err">내역을 불러오지 못했어요. <button className="fq-link" onClick={() => void history.reload()}>다시 시도</button></div> : null}
      {!history.loading && !history.error && history.data?.items.length === 0 ? <p className="fq-muted">충전 내역이 없어요.</p> : null}
      <ul className="fq-list">
        {history.data?.items.map((item) => <li key={item.chargeId}>
          <span className="fq-dot" aria-hidden="true" /><div><b>{won(item.amount)} 충전</b>
            <small className="fq-muted">{new Date(item.paidAt).toLocaleString("ko-KR")}</small></div>
          <span className="fq-chip">{statusLabel(item.status)}</span>
          {item.refundable ? <button className="fq-btn is-sm is-ghost" disabled={busyId !== null}
            onClick={() => void refund(item).catch(() => undefined)}>{busyId === item.chargeId ? "요청 중…" : "환불"}</button>
            : <small className="fq-muted">{reasonLabel(item.notRefundableReason)}</small>}
        </li>)}
      </ul>
      {history.data ? <div className="fq-between" style={{ marginTop: 18 }}>
        <button className="fq-btn is-ghost is-sm" disabled={page <= 0} onClick={() => setPage((p) => p - 1)}>이전</button>
        <span className="fq-muted">{history.data.totalPages === 0 ? 0 : page + 1} / {history.data.totalPages}</span>
        <button className="fq-btn is-ghost is-sm" disabled={page + 1 >= history.data.totalPages} onClick={() => setPage((p) => p + 1)}>다음</button>
      </div> : null}
    </section>
  </div>;
}
