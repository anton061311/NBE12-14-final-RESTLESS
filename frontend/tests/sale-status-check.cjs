// 판매 상태 계산과 다음 갱신 시각 검사. 실행: node tests/sale-status-check.cjs
const fs = require('node:fs');
const path = require('node:path');
const ts = require('typescript');
const vm = require('node:vm');
const assert = require('node:assert/strict');

const compile = (rel, requireShim) => {
  const src = fs.readFileSync(path.join(__dirname, rel), 'utf8');
  const js = ts.transpileModule(src, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2022 } }).outputText;
  const m = { exports: {} };
  vm.runInNewContext(js, { module: m, exports: m.exports, require: requireShim, Date, Number, Math, String });
  return m.exports;
};
const format = compile('../src/lib/format.ts', () => ({}));
const s = compile('../src/lib/schedule.ts', (id) => (id === './format' ? format : id === 'react' ? { useEffect() {}, useRef: (v) => ({ current: v }) } : {}));

const now = Date.parse('2026-12-01T12:00:00Z');
const at = (sec) => new Date(now + sec * 1000).toISOString();

// 공연: 서버가 UPCOMING이라고 줬어도 오픈 시각이 지나면 예매 중
assert.equal(s.concertSale({ saleStatus: 'UPCOMING', bookingOpensAt: at(60), bookingClosesAt: at(3600) }, now), 'UPCOMING');
assert.equal(s.concertSale({ saleStatus: 'UPCOMING', bookingOpensAt: at(-1), bookingClosesAt: at(3600) }, now), 'ON_SALE');
assert.equal(s.concertSale({ saleStatus: 'ON_SALE', bookingOpensAt: at(-60), bookingClosesAt: at(3600) }, now), 'ON_SALE');
assert.equal(s.concertSale({ saleStatus: 'ON_SALE', bookingOpensAt: at(-60), bookingClosesAt: at(0) }, now), 'ENDED');
assert.equal(s.concertSale({ saleStatus: 'ENDED', bookingOpensAt: null, bookingClosesAt: at(-60) }, now), 'ENDED');

// 드롭: 화면을 연 시점의 UPCOMING이 오픈 뒤에 남지 않는다. 끝난 드롭은 시각과 무관하게 끝
assert.equal(s.dropSale({ saleStatus: 'UPCOMING', opensAt: at(60), closesAt: at(3600) }, now), 'UPCOMING');
assert.equal(s.dropSale({ saleStatus: 'UPCOMING', opensAt: at(0), closesAt: at(3600) }, now), 'ON_SALE');
assert.equal(s.dropSale({ saleStatus: 'ON_SALE', opensAt: at(-60), closesAt: at(-1) }, now), 'ENDED');
assert.equal(s.dropSale({ saleStatus: 'SOLD_OUT', opensAt: at(-60), closesAt: at(3600) }, now), 'ENDED');
assert.equal(s.dropSale({ saleStatus: 'CLOSED', opensAt: at(-60), closesAt: at(3600) }, now), 'ENDED');

// 다음 갱신 시각: 가장 이른 시각, 방금 지난 시각 포함, 30초 넘게 지난 시각과 빈 값은 건너뜀
assert.equal(s.nextBoundary([at(120), at(60), null, undefined], now), at(60));
assert.equal(s.nextBoundary([at(120), at(-5)], now), at(-5));
assert.equal(s.nextBoundary([at(120), at(-31)], now), at(120));
assert.equal(s.nextBoundary([at(-31), null], now), null);
assert.equal(s.nextBoundary([], now), null);

console.log('sale-status-check ok');
