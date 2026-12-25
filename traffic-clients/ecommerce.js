#!/usr/bin/env node
import { runClient } from "./run-client.js";

runClient({
  label: "ecommerce",
  clientId: process.env.CLIENT_ID ?? "ecommerce-client",
  targetName: process.env.TARGET_NAME ?? "E-commerce Storefront",
  targetId: process.env.TARGET_ID ? Number(process.env.TARGET_ID) : undefined,
  pattern: /** @type {"steady"|"burst"|"ramp"} */ (process.env.PATTERN ?? "burst"),
  rps: Number(process.env.RPS ?? 18),
  durationSeconds: Number(process.env.DURATION_SECONDS ?? 120),
  failRate: Number(process.env.FAIL_RATE ?? 0.02),
}).catch((error) => {
  console.error(`[ecommerce] failed: ${error.message}`);
  process.exitCode = 1;
});
