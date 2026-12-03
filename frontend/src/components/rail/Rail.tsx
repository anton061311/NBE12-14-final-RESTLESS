"use client";

import Link from "next/link";
import { useEffect, useRef, useState, type ReactNode } from "react";
import ChapterHud from "@/components/chapter/ChapterHud";
import Poster, { PALETTES } from "@/components/Poster";
import { ramp, smooth } from "@/lib/chapters";
import { useIntro } from "@/lib/intro";
import { useScrollProgress } from "@/lib/scroll";
import "./rail.css";

/** 진열대 카드 하나. 도메인 화면이 자기 데이터를 이 모양으로 바꿔 넘긴다 */
export type RailItem = {
  key: number | string;
  href: string;
  /** 그래픽 포스터와 무대 색을 고르는 수 */
  seed: number;
  /** 포스터와 뒤로 흐르는 큰 글자, 위치 표시에 쓰는 짧은 이름 */
  word: string;
  kicker: string;
  imageUrl?: string | null;
  /** live는 남은 시간을 강조하고, ended는 사진을 흑백으로 어둡게 한다 */
  tone?: "live" | "ended";
  chips: ReactNode;
  title: string;
  meta: ReactNode;
};

export const railColors = (seed: number) => PALETTES[seed % PALETTES.length];

/**
 * 이벤트 진열대. 넓은 화면에서는 세로 스크롤을 가로 이동으로 바꾸고, 카드마다 앞뒤 30%는 멈춰 선다.
 * 좁은 화면이나 연출을 끈 상태에서는 손으로 넘기는 가로 목록이 되고, 세로 휠로도 한 장씩 넘긴다.
 */
export function Rail({ items, label, skipTo, ratio = "4 / 5" }: { items: RailItem[]; label: string; skipTo: string; ratio?: string }) {
  const rootRef = useRef<HTMLElement>(null);
  const stageRef = useRef<HTMLDivElement>(null);
  const trackRef = useRef<HTMLDivElement>(null);
  const [active, setActive] = useState(0);
  // 연출을 끄면 넓은 화면에서도 스크롤을 가로 이동으로 바꾸지 않고, 손으로 넘기는 가로 목록으로 둔다
  const flat = useIntro() === false;

  useEffect(() => {
    const root = rootRef.current!;
    const stage = stageRef.current!;
    const track = trackRef.current!;
    const mq = window.matchMedia("(min-width: 761px)");
    const wide = { get matches() { return !flat && mq.matches; } };
    const reduce = window.matchMedia("(prefers-reduced-motion: reduce)").matches;
    const n = items.length;
    let target = 0;
    let shown = 0;
    let raf = 0;
    let cur = -1;
    // 카드 하나가 가운데 올 때의 트랙 이동 거리
    let stops: number[] = [];
    // 세로 휠로 한 장 넘긴 뒤 이 시각까지는 다음 장으로 넘기지 않는다
    let wheelLock = 0;

    const measure = () => {
      const cards = Array.from(track.children) as HTMLElement[];
      if (!wide.matches) {
        root.style.height = "";
        track.style.transform = "";
        stops = [];
        return;
      }
      const mid = stage.clientWidth / 2;
      stops = cards.map((c) => c.offsetLeft + c.offsetWidth / 2 - mid);
      root.style.height = `${stage.offsetHeight + Math.max(1, n) * window.innerHeight * 1.1}px`;
    };
    const read = () => {
      const rect = root.getBoundingClientRect();
      const span = root.offsetHeight - stage.offsetHeight;
      target = span > 0 ? Math.min(1, Math.max(0, -rect.top / span)) : 0;
    };
    const frame = () => {
      raf = 0;
      shown += (target - shown) * 0.14;
      if (Math.abs(target - shown) < 0.0005) shown = target;
      root.style.setProperty("--p", shown.toFixed(4));
      if (wide.matches && stops.length) {
        // 카드마다 앞뒤 30%는 멈추고 가운데 40%에서 다음 카드로 미끄러진다
        const x = shown * (n - 1);
        const seg = Math.min(n - 2, Math.max(0, Math.floor(x)));
        const f = n > 1 ? smooth(ramp(x - seg, 0.3, 0.7)) : 0;
        const pos = n > 1 ? stops[seg] + (stops[seg + 1] - stops[seg]) * f : stops[0];
        track.style.transform = `translate3d(${-pos}px, 0, 0)`;
      }
      const mid = stage.getBoundingClientRect().left + stage.clientWidth / 2;
      let best = 0;
      let bestD = Infinity;
      (Array.from(track.children) as HTMLElement[]).forEach((el, i) => {
        const r = el.getBoundingClientRect();
        const d = (r.left + r.width / 2 - mid) / stage.clientWidth;
        el.style.setProperty("--d", reduce ? "0" : Math.max(-1, Math.min(1, d)).toFixed(3));
        if (Math.abs(d) < bestD) {
          bestD = Math.abs(d);
          best = i;
        }
      });
      if (best !== cur) {
        cur = best;
        setActive(best);
      }
      if (shown !== target) raf = requestAnimationFrame(frame);
    };
    const kick = () => {
      if (!raf) raf = requestAnimationFrame(frame);
    };
    const onScroll = () => {
      read();
      kick();
    };
    const onResize = () => {
      measure();
      read();
      kick();
    };
    /**
     * 가로 목록일 때 세로 휠을 가로 이동으로 바꾼다. 가로 휠이 없는 마우스도 넘길 수 있게 한다.
     * 가로 움직임이 더 큰 입력(트랙패드, Shift+휠)은 브라우저에 맡기고, 끝 카드에서는 페이지 스크롤로 넘겨 준다.
     * 트랙패드 관성처럼 이어지는 입력은 잠금을 늘려 한 번의 손짓에 한 장만 넘긴다.
     */
    const onWheel = (e: WheelEvent) => {
      if (wide.matches || e.ctrlKey || Math.abs(e.deltaY) <= Math.abs(e.deltaX)) return;
      const max = track.scrollWidth - track.clientWidth;
      const dir = Math.sign(e.deltaY);
      if (max <= 1 || (dir > 0 ? track.scrollLeft >= max - 2 : track.scrollLeft <= 2)) return;
      // 관성 스크롤(Lenis)이 페이지를 함께 움직이지 않게 여기서 멈춘다
      e.preventDefault();
      e.stopPropagation();
      const t = performance.now();
      if (t < wheelLock) {
        wheelLock = Math.max(wheelLock, t + 160);
        return;
      }
      wheelLock = t + 420;
      const box = track.getBoundingClientRect();
      const centers = (Array.from(track.children) as HTMLElement[]).map((c) => {
        const r = c.getBoundingClientRect();
        return r.left + r.width / 2 - box.left + track.scrollLeft;
      });
      const mid = track.scrollLeft + track.clientWidth / 2;
      const now = centers.reduce((bi, c, i) => (Math.abs(c - mid) < Math.abs(centers[bi] - mid) ? i : bi), 0);
      const next = Math.min(centers.length - 1, Math.max(0, now + dir));
      track.scrollTo({ left: centers[next] - track.clientWidth / 2, behavior: reduce ? "auto" : "smooth" });
    };
    measure();
    read();
    shown = target;
    kick();
    window.addEventListener("scroll", onScroll, { passive: true });
    window.addEventListener("resize", onResize);
    track.addEventListener("scroll", kick, { passive: true });
    track.addEventListener("wheel", onWheel, { passive: false });
    mq.addEventListener("change", onResize);
    const ro = new ResizeObserver(onResize);
    ro.observe(track);
    return () => {
      cancelAnimationFrame(raf);
      window.removeEventListener("scroll", onScroll);
      window.removeEventListener("resize", onResize);
      track.removeEventListener("scroll", kick);
      track.removeEventListener("wheel", onWheel);
      mq.removeEventListener("change", onResize);
      ro.disconnect();
      root.style.height = "";
    };
  }, [items.length, flat]);

  const a = items[Math.min(active, items.length - 1)];
  const [c1, c2] = railColors(a.seed);

  return (
    <section ref={rootRef} className={`fq-rail${flat ? " is-flat" : ""}`} aria-label={label} style={{ "--c1": c1, "--c2": c2 } as React.CSSProperties}>
      <div ref={stageRef} className="fq-rail-stage">
        <div className="fq-rail-wash" aria-hidden="true" />
        <div key={a.key} className="fq-rail-bigword" aria-hidden="true">
          <span>{`${a.word} `.repeat(6)}</span>
        </div>
        <div ref={trackRef} className="fq-rail-track">
          {items.map((it, i) => (
            <Link key={it.key} href={it.href} className={`fq-rail-card${it.tone ? ` is-${it.tone}` : ""}${i === active ? " is-active" : ""}`} style={{ "--tilt": i % 2 ? 1 : -1 } as React.CSSProperties}>
              <span className="fq-rail-no fq-num" aria-hidden="true">
                {String(i + 1).padStart(2, "0")}
              </span>
              <div className="fq-rail-art">
                <Poster seed={it.seed} word={it.word} kicker={it.kicker} imageUrl={it.imageUrl} ratio={ratio} />
              </div>
              <div className="fq-rail-info">
                <div className="fq-row">{it.chips}</div>
                <h3>{it.title}</h3>
                <p className="fq-rail-when">{it.meta}</p>
              </div>
            </Link>
          ))}
        </div>
        {flat ? null : <ChapterHud names={items.map((x) => x.word)} index={Math.min(active, items.length - 1)} skipTo={skipTo} />}
      </div>
    </section>
  );
}

/** 지난 이벤트. 끝난 카드를 꺼진 화면처럼 흑백으로 어둡게 모은다 */
export function RailArchive({ title, items }: { title: string; items: Pick<RailItem, "key" | "href" | "seed" | "word" | "kicker" | "imageUrl" | "title" | "meta">[] }) {
  const ref = useRef<HTMLElement>(null);
  useScrollProgress(ref, undefined, "enter");
  return (
    <section ref={ref} className="fq-rail-archive">
      <span className="fq-rail-kicker">ARCHIVE</span>
      <h2>{title}</h2>
      <div className="fq-rail-archive-grid">
        {items.map((it, i) => (
          <Link key={it.key} href={it.href} className="fq-rail-archive-card" style={{ animationDelay: `${i * 80}ms` }}>
            <Poster seed={it.seed} word={it.word} kicker={it.kicker} imageUrl={it.imageUrl} ratio="1 / 1" />
            <b>{it.title}</b>
            <small>{it.meta}</small>
          </Link>
        ))}
      </div>
    </section>
  );
}
