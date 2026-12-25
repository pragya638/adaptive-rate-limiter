import test from "node:test";
import assert from "node:assert/strict";
import http from "node:http";
import {
  createStats,
  createWaiter,
  makeHttpSender,
  parseConfig,
  runTrafficLoop,
  targetRpsForElapsed,
} from "./external-traffic-client-core.mjs";

function createVirtualClock() {
  let nowMs = 0;
  const timers = [];
  return {
    now: () => nowMs,
    wait: (ms) =>
      new Promise((resolve) => {
        if (ms <= 0) {
          setImmediate(resolve);
          return;
        }
        timers.push({ at: nowMs + ms, resolve });
      }),
    async advanceTo(targetMs) {
      for (;;) {
        await new Promise((r) => setImmediate(r));
        timers.sort((a, b) => a.at - b.at);
        const next = timers[0];
        if (!next || next.at > targetMs) break;
        nowMs = next.at;
        timers.shift();
        next.resolve();
      }
      nowMs = Math.max(nowMs, targetMs);
      await new Promise((r) => setImmediate(r));
    },
    pendingTimers: () => timers.length,
  };
}

function baseEnv(overrides = {}) {
  return {
    TRAFFIC_CLIENT_ID: "externalclienta",
    TRAFFIC_API_KEY: "unused-test-value",
    TRAFFIC_PROFILE: "normal",
    TRAFFIC_RPS: "2",
    TRAFFIC_DURATION_SEC: "5",
    TRAFFIC_MAX_INFLIGHT: "4",
    ...overrides,
  };
}

async function drive(clock, loopPromise, maxVirtualMs) {
  let settled = false;
  loopPromise.then(() => { settled = true; }, () => { settled = true; });
  const stepMs = 25;
  while (!settled && clock.now() < maxVirtualMs) {
    await clock.advanceTo(clock.now() + stepMs);
  }
  assert.equal(settled, true, "traffic loop did not settle within virtual time budget");
  return loopPromise;
}

test("parseConfig validates required credentials and bounds", () => {
  assert.throws(() => parseConfig({}), /TRAFFIC_CLIENT_ID is required/);
  assert.throws(() => parseConfig(baseEnv({ TRAFFIC_API_KEY: "  " })), /TRAFFIC_API_KEY is required/);
  const cfg = parseConfig(baseEnv({ TRAFFIC_RPS: "0.15", TRAFFIC_DURATION_SEC: "30" }));
  assert.equal(cfg.baseRps, 0.15);
  assert.equal(cfg.durationSec, 30);
  assert.equal(cfg.gatewayUrl, "http://127.0.0.1:18087/gateway/34/");
});

test("sub-1 RPS respects duration and never schedules past the monotonic deadline", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "0.15", TRAFFIC_DURATION_SEC: "30" }));
  const sendAt = [];
  const sendOne = async (stats) => {
    sendAt.push(clock.now());
    stats.ok += 1;
    stats.sent += 1;
    stats.latencySum += 10;
  };
  const logs = [];
  const loop = runTrafficLoop({
    config,
    sendOne,
    now: clock.now,
    wait: clock.wait,
    log: (s) => logs.push(s),
  });
  const result = await drive(clock, loop, 60000);
  assert.equal(result.stopReason, "deadline");
  assert.equal(result.stats.sent, 5);
  assert.equal(result.elapsedSec, 30);
  assert.equal(result.overshootSec, 0);
  assert.deepEqual(sendAt, [0, 6666.666666666667, 13333.333333333334, 20000, 26666.666666666668]);
  assert.ok(sendAt.every((t) => t < 30000));
  const summary = logs.join("");
  assert.match(summary, /targetDuration=30s elapsed=30\.0s overshoot=0\.0s/);
  assert.doesNotMatch(summary, /unused-test-value/);
});

test("normal RPS paces requests accurately", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "2", TRAFFIC_DURATION_SEC: "5" }));
  const sendAt = [];
  const sendOne = async (stats) => {
    sendAt.push(clock.now());
    stats.ok += 1;
    stats.sent += 1;
    stats.latencySum += 20;
  };
  const result = await drive(clock, runTrafficLoop({
    config,
    sendOne,
    now: clock.now,
    wait: clock.wait,
  }), 20000);
  assert.equal(result.stopReason, "deadline");
  assert.equal(result.stats.sent, 10);
  assert.equal(result.elapsedSec, 5);
  assert.equal(result.overshootSec, 0);
  assert.deepEqual(sendAt, [0, 500, 1000, 1500, 2000, 2500, 3000, 3500, 4000, 4500]);
});

test("high RPS honours maxInflight and avoids busy-waiting", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "40", TRAFFIC_DURATION_SEC: "2", TRAFFIC_MAX_INFLIGHT: "3" }));
  let active = 0;
  let maxActive = 0;
  let waitCalls = 0;
  const sendAt = [];
  const sendOne = async (stats) => {
    sendAt.push(clock.now());
    active += 1;
    maxActive = Math.max(maxActive, active);
    await clock.wait(120);
    active -= 1;
    stats.rateLimited += 1;
    stats.sent += 1;
    stats.latencySum += 120;
  };
  const result = await drive(clock, runTrafficLoop({
    config,
    sendOne,
    now: clock.now,
    wait: (ms) => { waitCalls += 1; return clock.wait(ms); },
  }), 20000);
  assert.equal(result.stopReason, "deadline");
  assert.ok(sendAt.every((t) => t < 2000), "scheduled a request after the deadline");
  assert.ok(result.overshootSec <= 0.15, `in-flight drain overshoot too large: ${result.overshootSec}`);
  assert.ok(maxActive <= 3, `maxActive=${maxActive} exceeded cap`);
  assert.ok(result.stats.sent >= 10);
  assert.equal(result.stats.sent, result.stats.rateLimited);
  assert.ok(waitCalls > 0 && waitCalls < 500, `unexpected wait call count ${waitCalls}`);
});

test("duration shorter than one request interval sends at most one request", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "0.1", TRAFFIC_DURATION_SEC: "1" }));
  const sendAt = [];
  const result = await drive(clock, runTrafficLoop({
    config,
    sendOne: async (stats) => {
      sendAt.push(clock.now());
      stats.ok += 1;
      stats.sent += 1;
      stats.latencySum += 5;
    },
    now: clock.now,
    wait: clock.wait,
  }), 10000);
  assert.equal(result.elapsedSec, 1);
  assert.equal(result.overshootSec, 0);
  assert.deepEqual(sendAt, [0]);
  assert.equal(result.stats.sent, 1);
});

test("in-flight request at the deadline is awaited and counted accurately", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "0.1", TRAFFIC_DURATION_SEC: "1" }));
  const result = await drive(clock, runTrafficLoop({
    config,
    sendOne: async (stats) => {
      await clock.wait(2500);
      stats.ok += 1;
      stats.sent += 1;
      stats.latencySum += 2500;
    },
    now: clock.now,
    wait: clock.wait,
  }), 20000);
  assert.equal(result.stopReason, "deadline");
  assert.equal(result.stats.sent, 1);
  assert.equal(result.stats.ok, 1);
  assert.equal(result.elapsedSec, 2.5);
  assert.equal(result.overshootSec, 1.5);
});

test("graceful shutdown stops scheduling promptly and awaits in-flight safely", async () => {
  const clock = createVirtualClock();
  const config = parseConfig(baseEnv({ TRAFFIC_RPS: "0.1", TRAFFIC_DURATION_SEC: "30" }));
  const abort = new AbortController();
  let stopping = false;
  const sendAt = [];
  const logs = [];
  const waiter = createWaiter(
    abort.signal,
    (ms, fn) => clock.wait(ms).then(fn),
    () => {},
  );
  const loop = runTrafficLoop({
    config,
    sendOne: async (stats) => {
      sendAt.push(clock.now());
      await clock.wait(50);
      stats.ok += 1;
      stats.sent += 1;
      stats.latencySum += 50;
    },
    now: clock.now,
    wait: waiter,
    isStopping: () => stopping,
    log: (s) => logs.push(s),
  });
  await clock.advanceTo(100);
  stopping = true;
  abort.abort();
  const result = await drive(clock, loop, 10000);
  assert.equal(result.stopReason, "shutdown");
  assert.deepEqual(sendAt, [0]);
  assert.equal(result.stats.sent, 1);
  assert.equal(result.elapsedSec, 0.1);
  assert.match(logs.join(""), /stopReason=shutdown/);
});

test("HTTP sender enforces request timeout without leaking credentials", async () => {
  const server = http.createServer(() => {});
  await new Promise((resolve) => server.listen(0, "127.0.0.1", resolve));
  const { port } = server.address();
  const config = parseConfig(baseEnv({
    GATEWAY_BASE_URL: `http://127.0.0.1:${port}`,
    TRAFFIC_REQUEST_TIMEOUT_MS: "1000",
  }));
  const logs = [];
  const stats = createStats();
  try {
    await makeHttpSender(config, (s) => logs.push(s))(stats);
  } finally {
    server.closeAllConnections?.();
    await new Promise((resolve) => server.close(resolve));
  }
  assert.equal(stats.sent, 1);
  assert.equal(stats.errors, 1);
  assert.equal(stats.ok, 0);
  const text = logs.join("");
  assert.match(text, /status=ERR/);
  assert.match(text, /TimeoutError/);
  assert.doesNotMatch(text, /unused-test-value/);
});

test("profile target RPS remains bounded and deterministic", () => {
  const ramp = parseConfig(baseEnv({ TRAFFIC_PROFILE: "ramp", TRAFFIC_RPS: "2", TRAFFIC_DURATION_SEC: "10" }));
  assert.ok(Math.abs(targetRpsForElapsed(ramp, 0) - 0.6) < 1e-9);
  assert.ok(Math.abs(targetRpsForElapsed(ramp, 10) - 4) < 1e-9);
  const recovery = parseConfig(baseEnv({ TRAFFIC_PROFILE: "recovery", TRAFFIC_RPS: "0.15", TRAFFIC_DURATION_SEC: "10" }));
  assert.ok(Math.abs(targetRpsForElapsed(recovery, 10) - 0.0225) < 1e-9);
});
