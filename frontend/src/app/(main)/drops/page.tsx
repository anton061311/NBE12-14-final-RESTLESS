"use client";

import LineArt from "@/components/LineArt";
import Link from "next/link";
import DomainBox from "@/components/finale/DomainBox";
import DropShow from "@/components/dropshow/DropShow";
import { IntroGate } from "@/lib/intro";
import { useRef, useState } from "react";
import { firstWord } from "@/components/Cards";
import LoadError from "@/components/LoadError";
import PastToggle from "@/components/PastToggle";
import { PALETTES } from "@/components/Poster";
import { Rail, RailArchive, type RailItem } from "@/components/rail/Rail";
import Tabs from "@/components/Tabs";
import { api } from "@/lib/api";
import { countdown, dateOnly, dateTime } from "@/lib/format";
import { useLoad, useNow } from "@/lib/hooks";
import { useScrollProgress } from "@/lib/scroll";
import type { DropItem, DropPage } from "@/lib/types";
import { dropSale } from "@/lib/schedule";
import "./drops.css";

type F = "ALL" | "ON_SALE" | "UPCOMING";
type State = Exclude<F, "ALL"> | "ENDED";
type Row = { d: DropItem; s: State };

/** 서버 상태와 시각으로 지금 상태를 정한다. 화면을 연 시점의 UPCOMING이 오픈 뒤에도 남지 않게 시각을 따른다 */
const stateOf = (d: DropItem, now: number): State => dropSale(d, now);
/** 포스터에 크게 쓸 단어. 아티스트와 투어 이름을 빼고 상품 이름을 고른다 */
function productWord(title: string) {
  const words = (title.split(">").pop() ?? title).trim().split(/\s+/).filter((w) => !["공식", "투어", "한정판", "세트"].includes(w));
  return words[0] ?? firstWord(title);
}
const colorOf = (dropId: number) => PALETTES[(dropId + 1) % PALETTES.length];

/** 드롭 한 줄을 진열대 카드로 바꾼다 */
function railItem({ d, s }: Row, now: number): RailItem {
  return {
    key: d.dropId,
    href: `/drops/detail?id=${d.dropId}`,
    seed: d.dropId + 1,
    word: productWord(d.title),
    kicker: `DROP #${String(d.dropId).padStart(3, "0")}`,
    imageUrl: d.imageUrl,
    tone: s === "ON_SALE" ? "live" : s === "ENDED" ? "ended" : undefined,
    chips: s === "ON_SALE" ? <span className="fq-chip is-live">판매 중</span> : s === "UPCOMING" ? <span className="fq-chip">오픈 예정</span> : <span className="fq-chip is-mute">판매 종료</span>,
    title: d.title,
    meta:
      s === "ON_SALE" ? (
        <>
          마감까지 <b className="fq-num">{countdown(d.closesAt, now)}</b>
        </>
      ) : s === "UPCOMING" ? (
        <>
          <b className="fq-num">{countdown(d.opensAt, now)}</b> 뒤 오픈 <small>{dateTime(d.opensAt)}</small>
        </>
      ) : (
        <>{dateOnly(d.closesAt)} 종료</>
      ),
  };
}

/**
 * 드롭 목록. 장 네 개로 이어지는 긴 스크롤 화면이다.
 * 1) 커튼: 화면이 고정된 채 물결 커튼이 끝까지 내려오고 제목이 커졌다가 걷힌다.
 * 2) 진열대: 카드마다 멈춰 서고, 멈춘 동안 무대가 그 카드 색으로 물들며 뒤로 큰 상품 이름이 흐른다. 공용 Rail을 쓴다.
 * 3) 다음 드롭: 오픈 예정 드롭을 화면 가득한 카운트다운으로 보여 준다.
 * 4) 지난 드롭: 지난 이벤트도 보기를 체크하면 끝난 드롭을 꺼진 것처럼 어둡게 모은다.
 */
export default function DropsPage() {
  const now = useNow();
  const [f, setF] = useState<F>("ALL");
  const [showPast, setShowPast] = useState(false);
  // 서버가 등록일 최신순으로 준다. 화면에서는 순서를 바꾸지 않는다
  const { data, error } = useLoad(() => api<DropPage>("/api/drops?sort=NEWEST").then((r) => r.items));
  const all: Row[] = (data ?? []).map((d) => ({ d, s: stateOf(d, now) }));
  // 끝난 드롭은 진열대에 올리지 않고, 체크했을 때만 아래 지난 드롭 장에 모은다
  const rail = all.filter((x) => x.s !== "ENDED" && (f === "ALL" || x.s === f));
  const ended = all.filter((x) => x.s === "ENDED");
  // 다음 드롭은 목록 순서와 상관없이 가장 먼저 열리는 드롭이다
  const next = all.filter((x) => x.s === "UPCOMING").sort((a, b) => +new Date(a.d.opensAt) - +new Date(b.d.opensAt))[0];
  const count = (x: F) => (data ? all.filter((y) => y.s !== "ENDED" && (x === "ALL" || y.s === x)).length : undefined);
  const live = count("ON_SALE") ?? 0;

  return (
    <div className="fq-dl">
      <IntroGate>
        <Curtain live={data ? live : null} />
        <DropShow skipTo="#drops-list" />
      </IntroGate>

      <div id="drops-list" className="fq-dl-tabs fq-list-bar">
        <Tabs
          label="드롭 필터"
          value={f}
          onChange={setF}
          items={[
            { value: "ALL", label: "전체", count: count("ALL") },
            { value: "ON_SALE", label: "판매 중", count: count("ON_SALE") },
            { value: "UPCOMING", label: "오픈 예정", count: count("UPCOMING") },
          ]}
        />
        <PastToggle checked={showPast} onChange={setShowPast} count={data ? ended.length : undefined} />
      </div>

      {error ? (
        <div className="fq-section">
          <LoadError error={error} />
        </div>
      ) : !data ? (
        <div className="fq-skel" style={{ height: 520, marginTop: 22 }} />
      ) : rail.length === 0 ? (
        <div className="fq-card is-pad fq-empty" style={{ marginTop: 22 }}>
          <LineArt kind="box" />
          <p>해당하는 드롭이 없어요.</p>
        </div>
      ) : (
        <Rail key={f} items={rail.map((x) => railItem(x, now))} label="드롭 목록" skipTo="#drops-after" />
      )}

      <div id="drops-after" />
      {f === "ALL" && next ? <NextDrop row={next} now={now} /> : null}
      {showPast && ended.length ? <RailArchive title="지난 드롭" items={ended.map((x) => railItem(x, now))} /> : null}
      <DomainBox domain="drop" />
    </div>
  );
}

/** 1장. 고정된 화면에서 커튼이 내려오고, 제목이 커졌다가, 커튼이 위로 걷힌다 */
function Curtain({ live }: { live: number | null }) {
  const ref = useRef<HTMLElement>(null);
  useScrollProgress(ref);
  return (
    <section ref={ref} className="fq-dl-curtain">
      <div className="fq-dl-curtain-stage">
        <div className="fq-dl-curtain-cloth">
          <div className="fq-dl-curtain-body">
            <div className="fq-dl-headline">
              <span className="fq-dl-word">EXPLORE ALL</span>
              <Seal />
              <span className="fq-dl-word">DROPS</span>
            </div>
            <p className="fq-dl-lead">
              수량이 정해진 한정판 굿즈예요. 대기열 순서대로 구매할 수 있어요.
              {live !== null ? <b> 지금 {live}개 판매 중.</b> : null}
            </p>
          </div>
          <div className="fq-dl-scallop" aria-hidden="true" />
        </div>
        <span className="fq-dl-curtain-hint" aria-hidden="true">
          아래로 스크롤하세요
        </span>
      </div>
    </section>
  );
}

/** 글자가 원을 따라 도는 인장 */
function Seal() {
  return (
    <span className="fq-dl-seal" aria-hidden="true">
      <svg viewBox="0 0 120 120">
        <defs>
          <path id="fq-dl-seal-path" d="M60,60 m-46,0 a46,46 0 1,1 92,0 a46,46 0 1,1 -92,0" />
        </defs>
        <text>
          <textPath href="#fq-dl-seal-path">LIMITED ✦ ONE TIME ONLY ✦ FANQ DROP ✦</textPath>
        </text>
      </svg>
      <i>Q</i>
    </span>
  );
}

/** 3장. 다음 드롭을 화면 가득한 카운트다운으로 */
function NextDrop({ row, now }: { row: Row; now: number }) {
  const ref = useRef<HTMLElement>(null);
  useScrollProgress(ref, undefined, "enter");
  const left = countdown(row.d.opensAt, now);
  const [c1, c2] = colorOf(row.d.dropId);
  return (
    <section ref={ref} className="fq-dl-next" style={{ "--c1": c1, "--c2": c2 } as React.CSSProperties}>
      <span className="fq-dl-kicker">NEXT DROP</span>
      <h2>{productWord(row.d.title)}</h2>
      <div className="fq-dl-clock fq-num" aria-label={`오픈까지 ${left}`}>
        {left.split("").map((ch, i) => (
          <span key={`${i}-${ch}`} className={/\d/.test(ch) ? "is-digit" : undefined}>
            {ch}
          </span>
        ))}
      </div>
      <p>
        {row.d.title}
        <br />
        {dateTime(row.d.opensAt)} 오픈
      </p>
      <Link href={`/drops/detail?id=${row.d.dropId}`} className="fq-dl-next-cta">
        상품 보기 →
      </Link>
    </section>
  );
}
