"use client";

import Link from "next/link";
import { usePathname } from "next/navigation";
import { useCallback, useEffect, useRef, useState } from "react";
import { ApiError, api } from "@/lib/api";
import { useAuth } from "@/lib/auth";
import { dateTime } from "@/lib/format";
import type { NotificationItem, NotificationPage } from "@/lib/types";
import "./NotificationBell.css";

const POLL_MS = 60_000;
/** 알림을 읽은 화면이 보내는 신호 */
export const NOTIFICATIONS_CHANGED = "fanq:notifications-changed";

export default function NotificationBell() {
  const pathname = usePathname();
  const { profile, ready } = useAuth();
  const [unread, setUnread] = useState(0);
  // 새 알림이 올 때마다 1씩 는다. key로 써서 같은 흔들림을 처음부터 다시 재생한다.
  const [ring, setRing] = useState(0);
  const [open, setOpen] = useState(false);
  const [items, setItems] = useState<NotificationItem[]>([]);
  const [loading, setLoading] = useState(false);
  const [error, setError] = useState<string | null>(null);
  const wrap = useRef<HTMLDivElement>(null);
  // 다음 조회 시각. 화면을 옮겨 다녀도 첫 무작위 대기를 다시 뽑지 않는다.
  const nextPollAt = useRef<number | null>(null);
  const lastUnread = useRef(0);
  const auctionDetail = /^\/auctions\/detail\/?$/.test(pathname);
  const signedIn = ready && !!profile;

  // 안 읽은 개수가 늘었을 때만 종을 흔든다. 접속 뒤 첫 조회에서 안 읽은 알림이 있어도 한 번 흔든다.
  const applyUnread = useCallback((count: number) => {
    if (count > lastUnread.current) setRing((n) => n + 1);
    lastUnread.current = count;
    setUnread(count);
  }, []);

  useEffect(() => {
    if (signedIn) return;
    lastUnread.current = 0;
    setRing(0);
    setUnread(0);
    setOpen(false);
    setItems([]);
    nextPollAt.current = null;
  }, [signedIn]);

  // 60초마다 안 읽은 개수를 조회한다. 탭이 보일 때만, 경매 상세에서는 멈춘다 (알림 정책 4절).
  useEffect(() => {
    if (!signedIn || auctionDetail) return;
    let alive = true;
    let timer: number | undefined;
    nextPollAt.current ??= Date.now() + Math.floor(Math.random() * POLL_MS);
    const load = () => {
      nextPollAt.current = Date.now() + POLL_MS;
      api<{ unreadCount: number }>("/api/me/notifications/unread-count")
        .then((response) => { if (alive) applyUnread(response.unreadCount); })
        .catch(() => {});
    };
    const schedule = () => {
      window.clearTimeout(timer);
      if (document.visibilityState !== "visible") return;
      timer = window.setTimeout(() => {
        if (Date.now() >= (nextPollAt.current ?? 0)) load();
        schedule();
      }, Math.max(0, (nextPollAt.current ?? 0) - Date.now()));
    };
    schedule();
    document.addEventListener("visibilitychange", schedule);
    return () => {
      alive = false;
      window.clearTimeout(timer);
      document.removeEventListener("visibilitychange", schedule);
    };
  }, [signedIn, auctionDetail, applyUnread]);

  // 읽음 처리 직후에는 바로 한 번 센다. 알림을 눌러 경매 상세로 옮긴 뒤에도 받는다.
  useEffect(() => {
    if (!signedIn) return;
    let alive = true;
    const onChanged = () => {
      nextPollAt.current = Date.now() + POLL_MS;
      api<{ unreadCount: number }>("/api/me/notifications/unread-count")
        .then((response) => { if (alive) applyUnread(response.unreadCount); })
        .catch(() => {});
    };
    window.addEventListener(NOTIFICATIONS_CHANGED, onChanged);
    return () => {
      alive = false;
      window.removeEventListener(NOTIFICATIONS_CHANGED, onChanged);
    };
  }, [signedIn, applyUnread]);

  useEffect(() => setOpen(false), [pathname]);

  useEffect(() => {
    if (!open) return;
    const onPointer = (event: PointerEvent) => {
      if (!wrap.current?.contains(event.target as Node)) setOpen(false);
    };
    const onKey = (event: KeyboardEvent) => {
      if (event.key === "Escape") setOpen(false);
    };
    document.addEventListener("pointerdown", onPointer);
    document.addEventListener("keydown", onKey);
    return () => {
      document.removeEventListener("pointerdown", onPointer);
      document.removeEventListener("keydown", onKey);
    };
  }, [open]);

  const openRecent = async () => {
    const next = !open;
    setOpen(next);
    if (!next) return;
    setLoading(true);
    setError(null);
    try {
      const page = await api<NotificationPage>("/api/me/notifications?size=5");
      setItems(page.items);
    } catch (reason) {
      setError((reason as ApiError).message || "알림을 불러오지 못했어요.");
    } finally {
      setLoading(false);
    }
  };

  if (!signedIn) return null;
  return (
    <div className="notification-bell-wrap" ref={wrap}>
      <button type="button" className="notification-bell" aria-label={`알림${unread ? ` ${unread}개 안 읽음` : ""}`}
        aria-expanded={open} onClick={openRecent}>
        <svg key={`bell-${ring}`} className={ring > 0 ? "is-ringing" : undefined} viewBox="0 0 24 24" aria-hidden="true">
          <path className="notification-bell-body" d="M18 9a6 6 0 0 0-12 0c0 7-3 7-3 9h18c0-2-3-2-3-9" />
          <path className="notification-bell-clapper" d="M10 21h4" />
        </svg>
        <span>알림</span>
        {unread > 0 ? <em key={`badge-${ring}`}>{unread > 99 ? "99+" : unread}</em> : null}
      </button>
      {open ? (
        <div className="notification-recent" role="dialog" aria-label="최근 알림">
          <div className="notification-recent-head"><b>최근 알림</b><Link href="/me/notifications" onClick={() => setOpen(false)}>모두 보기</Link></div>
          {loading ? <p className="fq-muted">불러오는 중…</p> : error ? <p className="fq-err" role="alert">{error}</p> : items.length === 0 ?
            <p className="fq-muted">새 알림이 없어요.</p> : items.map((item) => (
              <Link className={`notification-recent-item${item.read ? " is-read" : ""}`} key={item.notificationId}
                href={item.targetType === "PAYMENT_OPERATION_REVIEW" ? "/admin/payment-reviews" : "/me/notifications"}
                onClick={() => {
                  setOpen(false);
                  if (item.targetType === "PAYMENT_OPERATION_REVIEW" && !item.read) {
                    api(`/api/me/notifications/${item.notificationId}/read`, { method: "POST" })
                      .then(() => window.dispatchEvent(new Event(NOTIFICATIONS_CHANGED)))
                      .catch(() => {});
                  }
                }}>
                <b>{item.title}</b><span>{item.body}</span><small>{dateTime(item.occurredAt)}</small>
              </Link>
            ))}
        </div>
      ) : null}
    </div>
  );
}
