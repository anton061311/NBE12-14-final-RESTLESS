"use client";

import Link from "next/link";
import { usePathname, useRouter } from "next/navigation";
import { useEffect, useState } from "react";
import { useAuth } from "@/lib/auth";
import Constellation from "./Constellation";
import IntroToggle from "./IntroToggle";
import NotificationBell from "./NotificationBell";
import "./TopNav.css";

type Page = {
  href: string;
  /** 상단 메뉴 글자. 없으면 메뉴에 넣지 않고 제목에만 쓴다 */
  menu?: string;
  label: string;
  eyebrow: string;
  match?: string[];
};

const PAGES: Page[] = [
  { href: "/home", label: "홈", eyebrow: "LIVE SPACE" },
  { href: "/concerts", menu: "Ticketing", label: "공연, 티켓", eyebrow: "LIVE CONCERT", match: ["/concerts", "/performances"] },
  { href: "/drops", menu: "Limited Drop", label: "한정판 드롭", eyebrow: "LIMITED DROP" },
  { href: "/auctions", menu: "Auction", label: "라이브 경매", eyebrow: "LIVE AUCTION" },
  { href: "/fan-meetings", menu: "Fanmeeting", label: "팬미팅 추첨", eyebrow: "FAN MEETING" },
  { href: "/me", label: "마이페이지", eyebrow: "MY SPACE", match: ["/me", "/checkout", "/login", "/signup"] },
  // 관리자와 주최자에게만 보인다
  { href: "/admin", menu: "Console", label: "관리, 주최", eyebrow: "CONSOLE", match: ["/admin", "/organizer"] },
];

function activePage(pathname: string) {
  return PAGES.find((p) => (p.match ?? [p.href]).some((m) => pathname === m || pathname.startsWith(m + "/"))) ?? PAGES[0];
}

export default function TopNav({ children }: { children: React.ReactNode }) {
  const pathname = usePathname();
  const router = useRouter();
  const { profile, ready, logout } = useAuth();
  const allowedAdmin = profile?.role === "ADMIN" || profile?.role === "ORGANIZER";
  const menu = PAGES.filter((p) => p.menu && (p.href !== "/admin" || (ready && allowedAdmin)));
  const current = activePage(pathname);

  // 제목이 살짝 내려앉으며 바뀐다
  const [title, setTitle] = useState(current);
  const [swap, setSwap] = useState(false);
  useEffect(() => {
    if (title.href === current.href) return;
    setSwap(true);
    const t = setTimeout(() => {
      setTitle(current);
      setSwap(false);
    }, 180);
    return () => clearTimeout(t);
  }, [current, title.href]);

  return (
    <div className="u040">
      <div className="u040-sky" aria-hidden="true">
        <Constellation />
      </div>
      <section className="u040-main">
        {/* 제목 줄 하나에 왼쪽은 로고와 페이지 제목, 오른쪽은 메뉴와 알림, 프로필을 둔다 */}
        <header className="u040-head fq-top">
          <div className="fq-top-title">
            <Link href="/home" className="fq-top-logo" aria-label="FANQ 홈으로" aria-current={pathname === "/home" ? "page" : undefined}>
              Q
            </Link>
            <div>
              <small>FANQ {title.eyebrow}</small>
              <h1 className={swap ? "swap" : undefined}>{title.label}</h1>
            </div>
          </div>
        <nav className="fq-top-nav" aria-label="주 메뉴">
          {menu.map((p) => (
            <Link key={p.href} href={p.href} aria-current={p === current ? "page" : undefined}>
              {p.menu}
            </Link>
          ))}
        </nav>
        <div className="fq-top-r">
          <IntroToggle className="fq-top-icon" />
          <NotificationBell />
          {profile ? (
            <>
              <Link href="/me" className="fq-top-me" aria-label={`${profile.nickname}, 마이페이지`} aria-current={current.href === "/me" ? "page" : undefined}>
                <i aria-hidden="true" />
              </Link>
              {/* 로그인 버튼과 같은 자리, 맨 오른쪽에 둔다 */}
              <button
                type="button"
                className="fq-top-login"
                onClick={async () => {
                  await logout();
                  router.push("/home");
                }}
              >
                로그아웃
              </button>
            </>
          ) : (
            <Link href="/login" className="fq-top-login">
              {ready ? "로그인" : "…"}
            </Link>
          )}
        </div>
        </header>
        <div className="u040-body">{children}</div>
      </section>
    </div>
  );
}
