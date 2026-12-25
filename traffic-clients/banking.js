#!/usr/bin/env node
import { runClient } from "./run-client.js";

runClient({
  label: "banking",
  clientId: process.env.CLIENT_ID ?? "banking-client",
  targetName: process.env.TARGET_NAME ?? "Banking Operations",
  targetId: process.env.TARGET_ID ? Number(process.env.TARGET_ID) : undefined,
  pattern: /** @type {"steady"|"burst"|"ramp"} */ (process.env.PATTERN ?? "steady"),
  rps: Number(process.env.RPS ?? 8),
  durationSeconds: Number(process.env.DURATION_SECONDS ?? 120),
  failRate: Number(process.env.FAIL_RATE ?? 0),
}).catch((error) => {
  console.error(`[banking] failed: ${error.message}`);
  process.exitCode = 1;
});
