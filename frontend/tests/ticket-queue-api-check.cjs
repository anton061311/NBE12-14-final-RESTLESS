const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");
const assert = require("node:assert/strict");
const ts = require("typescript");
const source = fs.readFileSync(path.join(__dirname, "../src/lib/api.ts"), "utf8");
const js = ts.transpileModule(source, { compilerOptions: { module: ts.ModuleKind.CommonJS } }).outputText;
const requests = [];
const context = { exports: {}, localStorage: { getItem: () => "access", setItem() {}, removeItem() {} }, crypto: { randomUUID: () => "request-key" }, setTimeout,
  fetch: async (url, options) => { requests.push({ url, options }); return { status: 200, ok: true, text: async () => "{}" }; } };
vm.runInNewContext(js, context);
(async () => {
  await context.exports.api("/api/performances/1/queue/status", { headers: { "Queue-Ticket": "ticket" } });
  await context.exports.api("/api/ticket-reservations", { method: "POST", headers: { "Queue-Pass": "pass" }, idempotent: "key", body: { performanceId: 1, seatIds: [2] } });
  assert.equal(requests[0].options.headers["Queue-Ticket"], "ticket");
  assert.equal(requests[0].options.headers.Authorization, "Bearer access");
  assert.equal(requests[1].options.headers["Queue-Pass"], "pass");
  assert.equal(requests[1].options.headers["Idempotency-Key"], "key");
  assert.equal(requests[1].options.headers["Content-Type"], "application/json");
  assert.equal(requests[1].options.body, '{"performanceId":1,"seatIds":[2]}');
  console.log("대기표·입장권 헤더와 기존 인증·멱등성 헤더 검증 통과");
})().catch((error) => { console.error(error); process.exitCode = 1; });
