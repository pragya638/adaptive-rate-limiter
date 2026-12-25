#!/usr/bin/env node
/**
 * Starts the three independent demo traffic clients in parallel. Each client
 * authenticates with its own client id, so their traffic is attributed
 * separately in the dashboard (source = DEMO_CLIENT).
 *
 * Targets are resolved by name from /api/apis, so the seeder must have run
 * (start the backend with DEMO_SEED_TARGETS=true).
 */
import { spawn } from "node:child_process";
import { fileURLToPath } from "node:url";
import path from "node:path";

import { resolveTargetId } from "./lib/client.js";

const here = path.dirname(fileURLToPath(import.meta.url));
const gatewayUrl = (process.env.GATEWAY_URL ?? "http://127.0.0.1:8080").replace(/\/+$/, "");
const durationSeconds = Number(process.env.DURATION_SECONDS ?? 120);

const clients = [
  { script: "ecommerce.js", target: "E-commerce Storefront" },
  { script: "banking.js", target: "Banking Operations" },
  { script: "analytics.js", target: "Analytics Ingestion" },
];

console.log(
  `[orchestrate] gateway=${gatewayUrl} duration=${durationSeconds}s clients=${clients.length}`,
);

const children = [];
for (const client of clients) {
  let targetId;
  try {
    targetId = await resolveTargetId(gatewayUrl, client.target);
  } catch (error) {
    console.error(`[orchestrate] ${error.message}`);
    process.exit(1);
  }
  const child = spawn(process.execPath, [path.join(here, client.script)], {
    cwd: here,
    stdio: "inherit",
    env: {
      ...process.env,
      GATEWAY_URL: gatewayUrl,
      TARGET_ID: String(targetId),
      DURATION_SECONDS: String(durationSeconds),
    },
  });
  children.push(child);
}

const codes = await Promise.all(
  children.map(
    (child) =>
      new Promise((resolve) => {
        child.on("exit", (code) => resolve(code ?? 0));
      }),
  ),
);

if (codes.some((code) => code !== 0)) {
  console.error(`[orchestrate] at least one client exited with a non-zero code: ${codes.join(", ")}`);
  process.exitCode = 1;
} else {
  console.log("[orchestrate] all clients finished");
}
