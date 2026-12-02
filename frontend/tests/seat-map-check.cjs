const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const assert = require("node:assert/strict");
const ts = require("typescript");

const source = fs.readFileSync(path.join(__dirname, "../src/app/(main)/performances/seat-map.ts"), "utf8");
const js = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS, target: ts.ScriptTarget.ES2020 } }).outputText;
const context = { exports: {} };
vm.runInNewContext(js, context);
const { isRadialLayout, numberedSectionNames, radialLayoutCenter, sectionLabelPosition, sectionOutline, spacedMapSeats, seatPitch } = context.exports;

const grid = (rows, cols, pitch, section = "PERF") => {
  const seats = [];
  for (let r = 0; r < rows; r++) for (let c = 0; c < cols; c++)
    seats.push({ seatId: seats.length + 1, sectionLabel: section, rowLabel: String(r), seatNumber: String(c), posX: c * pitch, posY: r * pitch, grade: "VIP", price: 1, status: "AVAILABLE" });
  return seats;
};

// 성능 시드 배치: 10열 100석, 좌표 1칸 간격. 좌석이 겹치지 않게 넓힌다
const perf = grid(10, 100, 1);
const widened = spacedMapSeats(perf);
assert.equal(seatPitch(widened), 20);
assert.equal(widened.length, perf.length);
assert.equal(perf[1].posX, 1, "원본 좌석 배열은 바꾸지 않는다");
assert.deepEqual(widened.map((s) => s.seatId), perf.map((s) => s.seatId));

// 이미 넉넉한 배치는 좌표를 그대로 둔다
const normal = grid(3, 5, 30, "A");
const kept = spacedMapSeats(normal);
assert.deepEqual(kept.map((s) => [s.posX, s.posY]), normal.map((s) => [s.posX, s.posY]));

// 좌석 하나뿐인 배치도 깨지지 않는다
assert.equal(spacedMapSeats(grid(1, 1, 1)).length, 1);

// 대형 반원 배치는 DB 소수점 반올림으로 생긴 좌표 차이에 확대·재배치되지 않는다.
const radial = [];
for (let section = 0; section < 25; section++) for (let row = 0; row < 20; row++) for (let number = 0; number < 10; number++) {
  const angle = (165 - (section * 10 + number) * 150 / 249) * Math.PI / 180;
  const radius = 200 + row * 12;
  const sectionName = `${String.fromCharCode(65 + Math.floor(section / 2))}-${row < 10 ? 1 : 2}구역`;
  radial.push({ seatId: radial.length + 1, sectionLabel: sectionName, rowLabel: String(row + 1), seatNumber: String(number + 1), posX: +(1000 + radius * Math.cos(angle)).toFixed(2), posY: +(800 + radius * Math.sin(angle)).toFixed(2), grade: "VIP", price: 1, status: "AVAILABLE" });
}
assert.equal(isRadialLayout(radial), true);
assert.equal(new Set(radial.map((seat) => seat.sectionLabel)).size, 26, "각 반경 단에서 이웃한 방향 구역을 두 개씩 묶는다");
const radialCenter = radialLayoutCenter(radial);
assert.ok(Math.abs(radialCenter.x - 1000) < 0.1);
assert.ok(Math.abs(radialCenter.y - 800) < 0.1);
const firstSection = radial.filter((s) => s.sectionLabel === "A-1구역");
assert.ok(sectionOutline(firstSection, false, radialCenter).startsWith("M"));
const firstLabel = sectionLabelPosition(firstSection, false, radialCenter);
const firstLabelRadius = Math.hypot(firstLabel.x - radialCenter.x, firstLabel.y - radialCenter.y);
assert.ok(firstLabelRadius > 200 && firstLabelRadius < 310, "구역 이름은 해당 좌석 블록 안에 배치한다");
assert.deepEqual(spacedMapSeats(radial).map((s) => [s.posX, s.posY]), radial.map((s) => [s.posX, s.posY]));
assert.deepEqual([...numberedSectionNames(["10구역", "2구역", "1구역"]).values()], ["1구역", "2구역", "3구역"]);
console.log("좁은 좌석 배치 확대, 넉넉한 배치 유지 검증 통과");
