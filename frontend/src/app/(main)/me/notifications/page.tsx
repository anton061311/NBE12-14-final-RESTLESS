"use client";

import LineArt from "@/components/LineArt";
import { NOTIFICATIONS_CHANGED } from "@/components/NotificationBell";
import Link from "next/link";
import { useRouter } from "next/navigation";
import { useState } from "react";
import { ApiError, api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { dateTime } from "@/lib/format";
import { useLoad } from "@/lib/hooks";
import type { NotificationItem, NotificationPage } from "@/lib/types";
import "./notifications.css";

export default function NotificationsPage() {
  const { profile, ready } = useAuth();
  if (!ready) return <div className="fq-skel" style={{ height: 300 }} />;
  if (!profile) return <section className="fq-card is-pad fq-empty"><LineArt kind="ticket" /><h2>로그인이 필요해요</h2>
    <Link className="fq-btn is-grad" href="/login">로그인</Link></section>;
  return <NotificationsInner />;
}

function NotificationsInner() {
  const router = useRouter();
  const [page, setPage] = useState(0);
  const [actionError, setActionError] = useState<string | null>(null);
  const result = useLoad(() => api<NotificationPage>(`/api/me/notifications?page=${page}&size=20`), [page]);

  const targetHref = (item: NotificationItem): string | null => {
    if (item.targetType === "AUCTION") return `/auctions/detail?id=${item.targetId}`;
    if (item.targetType === "CREDIT_CHARGE") return "/me/credits/history";
    if (item.targetType === "FAN_MEETING") return `/fan-meetings/result?id=${item.targetId}`;
    if (item.targetType === "TICKET") return "/me/tickets";
    if (item.targetType === "ORDER") return "/me/orders";
    if (item.targetType === "PAYMENT_OPERATION_REVIEW") return "/admin/payment-reviews";
    return null;
  };
  const openItem = (item: NotificationItem) => {
    // 읽음 처리에 실패해도 이동은 한다.
    if (!item.read) {
      api(`/api/me/notifications/${item.notificationId}/read`, { method: "POST" })
        .then(() => window.dispatchEvent(new Event(NOTIFICATIONS_CHANGED)))
        .catch(() => {});
    }
    const href = targetHref(item);
    if (href) router.push(href);
  };
  const readAll = async () => {
    setActionError(null);
    try {
      await api("/api/me/notifications/read-all", { method: "POST" });
      window.dispatchEvent(new Event(NOTIFICATIONS_CHANGED));
      await result.reload();
    } catch (reason) {
      setActionError((reason as ApiError).message || "모두 읽음 처리에 실패했어요.");
    }
  };

  const data = result.data;
  return (
    <div className="fq-me">
      <section className="fq-card is-pad">
        <div className="fq-between"><div><span className="fq-eyebrow">알림함</span><h2>최근 알림</h2></div>
          <button className="fq-btn is-ghost" type="button" disabled={!data?.items.some((item) => !item.read)} onClick={readAll}>모두 읽음</button></div>
        {actionError ? <p className="fq-err" role="alert">{actionError}</p> : null}
        {result.loading && !data ? <p className="fq-muted">불러오는 중…</p> : result.error && !data ?
          <div className="fq-empty"><LineArt kind="ticket" /><p className="fq-err" role="alert">{result.error.message}</p>
            <button className="fq-btn is-ghost" onClick={() => void result.reload()}>다시 시도</button></div> : data?.items.length === 0 ?
            <div className="fq-empty"><LineArt kind="ticket" /><h3>알림이 없어요</h3><p className="fq-muted">새로운 소식이 생기면 여기에 표시할게요.</p></div> : (
              <ul className="fq-list">
                {(data?.items ?? []).map((item) => (
                  <li key={item.notificationId} className="fq-list-link">
                    <button type="button" className={`notification-list-item${item.read ? " is-read" : ""}`} onClick={() => openItem(item)}>
                      <span className="fq-dot" aria-hidden="true" />
                      <span className="notification-list-copy"><b>{item.title}</b><small>{item.body}</small><small className="fq-muted">{dateTime(item.occurredAt)}</small></span>
                      {!item.read ? <span className="fq-chip is-live">새 알림</span> : null}
                    </button>
                  </li>
                ))}
              </ul>
            )}
        {data && data.totalPages > 1 ? <div className="fq-row" style={{ justifyContent: "center", marginTop: 20 }}>
          <button className="fq-btn is-ghost" disabled={page === 0} onClick={() => setPage(page - 1)}>이전</button>
          <span className="fq-muted">{page + 1} / {data.totalPages}</span>
          <button className="fq-btn is-ghost" disabled={page + 1 >= data.totalPages} onClick={() => setPage(page + 1)}>다음</button>
        </div> : null}
      </section>
    </div>
  );
}
