#!/usr/bin/env node
import { runClient } from "./run-client.js";

runClient({
  label: "analytics",
  clientId: process.env.CLIENT_ID ?? "analytics-client",
  targetName: process.env.TARGET_NAME ?? "Analytics Ingestion",
  targetId: process.env.TARGET_ID ? Number(process.env.TARGET_ID) : undefined,
  pattern: /** @type {"steady"|"burst"|"ramp"} */ (process.env.PATTERN ?? "ramp"),
  rps: Number(process.env.RPS ?? 12),
  durationSeconds: Number(process.env.DURATION_SECONDS ?? 120),
  failRate: Number(process.env.FAIL_RATE ?? 0.05),
}).catch((error) => {
  console.error(`[analytics] failed: ${error.message}`);
  process.exitCode = 1;
});
