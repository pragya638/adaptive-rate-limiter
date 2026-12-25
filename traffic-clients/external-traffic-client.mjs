/**
 * Standalone external traffic client for the adaptive rate limiter gateway.
 *
 * Sends genuine HTTP requests through /gateway/{targetId}/** using credentials
 * supplied exclusively through environment variables. Traffic provenance is
 * determined server-side by the gateway; this client never sends a provenance
 * header and never writes to telemetry or Redis directly.
 *
 * Environment variables:
 *   GATEWAY_BASE_URL      default http://127.0.0.1:18087
 *   TRAFFIC_CLIENT_ID     required
 *   TRAFFIC_API_KEY       required
 *   TRAFFIC_TARGET_ID     default 34
 *   TRAFFIC_PROFILE       normal | ramp | spike | burst | recovery
 *   TRAFFIC_RPS           default 2
 *   TRAFFIC_DURATION_SEC  default 30
 *   TRAFFIC_MAX_INFLIGHT  default 4 (hard cap 16)
 *   TRAFFIC_REQUEST_TIMEOUT_MS default 20000
 */

import {
  createWaiter,
  makeHttpSender,
  parseConfig,
  runTrafficLoop,
} from "./external-traffic-client-core.mjs";

const config = parseConfig(process.env);
const log = (line) => process.stdout.write(line);
const abortController = new AbortController();
let stopping = false;

function requestStop(reason) {
  if (stopping) return;
  stopping = true;
  abortController.abort();
  log(`\nStopping (${reason})...\n`);
}

process.on("SIGINT", () => requestStop("SIGINT"));
process.on("SIGTERM", () => requestStop("SIGTERM"));

runTrafficLoop({
  config,
  sendOne: makeHttpSender(config, log),
  wait: createWaiter(abortController.signal),
  isStopping: () => stopping,
  log,
}).catch((err) => {
  process.stderr.write(`external-traffic-client failed: ${err.message}\n`);
  process.exitCode = 1;
});
