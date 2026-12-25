/**
 * Monotonic-clock scheduler for the standalone external traffic client.
 *
 * Keeps pacing, deadline enforcement and statistics independent from the HTTP
 * transport so they can be verified deterministically in tests. No secret
 * values are ever logged or returned by these helpers.
 */

export const DEFAULT_BASE = "http://127.0.0.1:18087";
export const MAX_ALLOWED_INFLIGHT = 16;
export const MAX_ALLOWED_RPS = 40;
export const MAX_ALLOWED_DURATION = 600;
export const VALID_PROFILES = new Set(["normal", "ramp", "spike", "burst", "recovery"]);

function intEnv(name, fallback, min, max, env) {
  const raw = env[name];
  if (raw === undefined || raw.trim() === "") return fallback;
  const n = Number(raw);
  if (!Number.isFinite(n)) throw new Error(`${name} must be a number`);
  return Math.max(min, Math.min(max, Math.round(n)));
}

function floatEnv(name, fallback, min, max, env) {
  const raw = env[name];
  if (raw === undefined || raw.trim() === "") return fallback;
  const n = Number(raw);
  if (!Number.isFinite(n)) throw new Error(`${name} must be a number`);
  return Math.max(min, Math.min(max, n));
}

function requiredEnv(name, env) {
  const value = env[name];
  if (!value || !value.trim()) {
    throw new Error(`${name} is required and must be supplied via environment`);
  }
  return value.trim();
}

export function parseConfig(env = process.env) {
  const baseUrl = (env.GATEWAY_BASE_URL || DEFAULT_BASE).replace(/\/+$/, "");
  const clientId = requiredEnv("TRAFFIC_CLIENT_ID", env);
  const apiKey = requiredEnv("TRAFFIC_API_KEY", env);
  const targetId = intEnv("TRAFFIC_TARGET_ID", 34, 1, Number.MAX_SAFE_INTEGER, env);
  const profile = env.TRAFFIC_PROFILE || "normal";
  const baseRps = floatEnv("TRAFFIC_RPS", 2, 0.1, MAX_ALLOWED_RPS, env);
  const durationSec = intEnv("TRAFFIC_DURATION_SEC", 30, 1, MAX_ALLOWED_DURATION, env);
  const maxInflight = intEnv("TRAFFIC_MAX_INFLIGHT", 4, 1, MAX_ALLOWED_INFLIGHT, env);
  const timeoutMs = intEnv("TRAFFIC_REQUEST_TIMEOUT_MS", 20000, 1000, 60000, env);

  if (!VALID_PROFILES.has(profile)) {
    throw new Error(`TRAFFIC_PROFILE must be one of ${[...VALID_PROFILES].join(", ")}`);
  }

  return {
    baseUrl,
    clientId,
    apiKey,
    targetId,
    profile,
    baseRps,
    durationSec,
    maxInflight,
    timeoutMs,
    gatewayUrl: `${baseUrl}/gateway/${targetId}/`,
  };
}

export function targetRpsForElapsed(config, elapsedSec) {
  const progress = Math.min(1, Math.max(0, elapsedSec / config.durationSec));
  switch (config.profile) {
    case "normal":
      return config.baseRps;
    case "ramp":
      return config.baseRps * (0.3 + 1.7 * progress);
    case "spike":
      return elapsedSec >= Math.floor(config.durationSec * 0.6)
        ? config.baseRps * 5
        : config.baseRps * 0.5;
    case "burst":
      return elapsedSec % 6 < 2 ? config.baseRps * 6 : config.baseRps * 0.4;
    case "recovery":
      return config.baseRps * Math.max(0.15, 1 - 0.85 * progress);
    default:
      return config.baseRps;
  }
}

export function createStats() {
  return { sent: 0, ok: 0, rateLimited: 0, errors: 0, latencySum: 0 };
}

export function recordResponse(stats, status, latencyMs) {
  stats.sent += 1;
  stats.latencySum += latencyMs;
  if (status >= 200 && status < 300) stats.ok += 1;
  else if (status === 429) stats.rateLimited += 1;
  else stats.errors += 1;
}

export function firstHeader(headers, name) {
  const raw = headers?.get?.(name);
  if (!raw) return null;
  return raw.split(",")[0].trim();
}

export function createWaiter(signal, setTimer = (ms, fn) => setTimeout(fn, ms), clearTimer = clearTimeout) {
  return (ms) =>
    new Promise((resolve) => {
      if (signal?.aborted || ms <= 0) {
        setImmediate(resolve);
        return;
      }
      let settled = false;
      const finish = () => {
        if (settled) return;
        settled = true;
        signal?.removeEventListener("abort", onAbort);
        resolve();
      };
      const onAbort = () => {
        clearTimer(timer);
        finish();
      };
      const timer = setTimer(ms, () => {
        clearTimer(timer);
        finish();
      });
      signal?.addEventListener("abort", onAbort, { once: true });
    });
}

export async function runTrafficLoop({
  config,
  sendOne,
  now = () => performance.now(),
  wait = createWaiter(),
  isStopping = () => false,
  log = () => {},
  stats = createStats(),
}) {
  const start = now();
  const deadline = start + config.durationSec * 1000;
  const inflight = new Set();
  let nextDueAt = start;
  let tick = 0;
  let stopReason = null;

  log(
    `external-traffic-client profile=${config.profile} target=#${config.targetId} ` +
      `client=${config.clientId} baseRps=${config.baseRps} ` +
      `duration=${config.durationSec}s maxInflight=${config.maxInflight} url=${config.gatewayUrl}\n`,
  );

  while (!isStopping()) {
    const current = now();
    if (current >= deadline) {
      stopReason = "deadline";
      break;
    }

    const elapsedSec = (current - start) / 1000;
    const desiredRps = targetRpsForElapsed(config, elapsedSec);
    const spacingMs = 1000 / desiredRps;
    const canSend = inflight.size < config.maxInflight;

    if (canSend && current >= nextDueAt) {
      const p = Promise.resolve()
        .then(() => sendOne(stats))
        .finally(() => inflight.delete(p));
      inflight.add(p);
      nextDueAt = current + spacingMs;
      tick += 1;
      if (tick % 5 === 0) {
        const avg = stats.sent ? Math.round(stats.latencySum / stats.sent) : 0;
        log(
          `progress t+${Math.round(elapsedSec)}s targetRps=${desiredRps.toFixed(2)} ` +
            `sent=${stats.sent} ok=${stats.ok} 429=${stats.rateLimited} ` +
            `errors=${stats.errors} avgLatency=${avg}ms\n`,
        );
      }
      continue;
    }

    const remainingMs = Math.max(0, deadline - now());
    if (remainingMs <= 0) {
      stopReason = "deadline";
      break;
    }
    const waitMs = Math.min(canSend ? Math.max(0, nextDueAt - now()) : remainingMs, remainingMs);
    if (canSend) {
      await wait(waitMs);
    } else {
      await Promise.race([wait(waitMs), ...inflight]);
    }
    if (isStopping()) {
      stopReason = "shutdown";
      break;
    }
  }

  if (!stopReason && isStopping()) stopReason = "shutdown";

  const results = await Promise.allSettled([...inflight]);
  for (const result of results) {
    if (result.status === "rejected") {
      stats.errors += 1;
    }
  }

  const elapsedSec = (now() - start) / 1000;
  const avg = stats.sent ? Math.round(stats.latencySum / stats.sent) : 0;
  const overshootSec = Math.max(0, elapsedSec - config.durationSec);
  log(
    `summary targetDuration=${config.durationSec}s elapsed=${elapsedSec.toFixed(1)}s ` +
      `overshoot=${overshootSec.toFixed(1)}s stopReason=${stopReason ?? "deadline"} ` +
      `sent=${stats.sent} ok=${stats.ok} 429=${stats.rateLimited} errors=${stats.errors} ` +
      `avgLatency=${avg}ms observedRps=${(stats.sent / Math.max(elapsedSec, 0.001)).toFixed(2)}\n`,
  );

  return { stats, elapsedSec, overshootSec, stopReason, inFlightFailures: results.filter((r) => r.status === "rejected").length };
}

export function makeHttpSender(config, log = () => {}) {
  return async (stats) => {
    const started = performance.now();
    let status = 0;
    let headers = null;
    let error = null;
    try {
      const res = await fetch(config.gatewayUrl, {
        method: "GET",
        headers: {
          Accept: "application/json",
          "X-Client-Id": config.clientId,
          "X-API-Key": config.apiKey,
        },
        signal: AbortSignal.timeout(config.timeoutMs),
      });
      status = res.status;
      headers = res.headers;
      await res.arrayBuffer();
    } catch (ex) {
      error = ex?.name || "request-failed";
    }
    const latencyMs = Math.round(performance.now() - started);
    recordResponse(stats, status, latencyMs);

    const limit = firstHeader(headers, "X-RateLimit-Limit");
    const remaining = firstHeader(headers, "X-RateLimit-Remaining");
    const upstream = firstHeader(headers, "X-Gateway-Upstream-Status");
    const source = firstHeader(headers, "X-Gateway-Traffic-Source");
    const gatewayError = firstHeader(headers, "X-Gateway-Error");
    const ts = new Date().toISOString();

    log(
      `${ts} status=${status || "ERR"} latency=${latencyMs}ms ` +
        `limit=${limit ?? "-"} remaining=${remaining ?? "-"} ` +
        `upstream=${upstream ?? "-"} source=${source ?? "-"} ` +
        `error=${gatewayError ?? error ?? "-"}\n`,
    );
  };
}
