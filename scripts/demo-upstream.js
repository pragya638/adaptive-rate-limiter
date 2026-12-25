#!/usr/bin/env node
/**
 * Minimal local demo upstream for the adaptive rate limiter.
 *
 * Listens on 127.0.0.1:9090 and answers GET /ping. This is the exact loopback
 * target that the backend's SsrfGuard allows via app.outbound.allow-local-stub.
 * It is a local test fixture only and must never be exposed publicly.
 *
 * Failure injection: send header `X-Demo-Fail: true` (or ?fail=true) to get a
 * 500 response, so the gateway can observe real upstream server errors.
 */
import http from "node:http";

const port = Number(process.env.DEMO_UPSTREAM_PORT ?? 9090);
const host = process.env.DEMO_UPSTREAM_HOST ?? "127.0.0.1";
const latencyMs = Number(process.env.DEMO_UPSTREAM_LATENCY_MS ?? 15);
const startedAt = Date.now();
let served = 0;

function sendJson(res, status, payload) {
  const body = JSON.stringify(payload);
  res.writeHead(status, {
    "Content-Type": "application/json",
    "Cache-Control": "no-store",
    "X-Demo-Upstream": "true",
    "Content-Length": Buffer.byteLength(body),
  });
  res.end(body);
}

const server = http.createServer((req, res) => {
  const url = new URL(req.url ?? "/", `http://${req.headers.host ?? host}`);

  if (url.pathname === "/health") {
    sendJson(res, 200, {
      status: "ok",
      service: "demo-upstream",
      uptimeSeconds: Math.round((Date.now() - startedAt) / 1000),
      served,
    });
    return;
  }

  if (url.pathname !== "/ping") {
    sendJson(res, 404, { error: "not-found", path: url.pathname });
    return;
  }

  if (req.method !== "GET" && req.method !== "HEAD") {
    sendJson(res, 405, { error: "method-not-allowed", method: req.method });
    return;
  }

  served += 1;
  const fail =
    String(req.headers["x-demo-fail"] ?? "").toLowerCase() === "true" ||
    url.searchParams.get("fail") === "true";

  setTimeout(() => {
    if (fail) {
      sendJson(res, 500, { error: "demo-injected-failure", served });
      return;
    }
    sendJson(res, 200, {
      status: "ok",
      service: "demo-upstream",
      served,
      timestamp: new Date().toISOString(),
      clientId: req.headers["x-client-id"] ?? null,
    });
  }, latencyMs);
});

server.listen(port, host, () => {
  console.log(`[demo-upstream] listening on http://${host}:${port} (GET /ping)`);
});

function shutdown(signal) {
  console.log(`[demo-upstream] ${signal} received, shutting down`);
  server.close(() => process.exit(0));
}
process.on("SIGINT", () => shutdown("SIGINT"));
process.on("SIGTERM", () => shutdown("SIGTERM"));
