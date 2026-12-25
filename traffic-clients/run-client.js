/**
 * Generic demo load loop shared by the per-service clients.
 *
 * Each second it computes a target requests-per-second for the configured
 * pattern, then spaces that many requests across the second. Requests go
 * through the real gateway so limiter decisions, the EWMA controller and the
 * Isolation Forest ML service all see genuine traffic.
 */
import { resolveTargetId, sendGatewayRequest } from "./lib/client.js";
import { rateForPattern, sleep } from "./lib/patterns.js";

/**
 * @param {object} config
 * @param {string} config.label
 * @param {string} config.clientId
 * @param {string} [config.targetName]
 * @param {number} [config.targetId]
 * @param {"steady"|"burst"|"ramp"} [config.pattern]
 * @param {number} [config.rps]
 * @param {number} [config.durationSeconds]
 * @param {number} [config.failRate] 0..1 fraction of requests that inject 500s
 * @param {string} [config.gatewayUrl]
 */
export async function runClient(config) {
  const gatewayUrl = (config.gatewayUrl ?? process.env.GATEWAY_URL ?? "http://127.0.0.1:8080")
    .replace(/\/+$/, "");
  const label = config.label ?? config.clientId;
  const clientId = config.clientId;
  const pattern = config.pattern ?? "steady";
  const rps = Number(config.rps ?? 10);
  const durationSeconds = Number(config.durationSeconds ?? 120);
  const failRate = Math.min(1, Math.max(0, Number(config.failRate ?? 0)));

  const targetId =
    config.targetId ??
    (await resolveTargetId(gatewayUrl, config.targetName ?? "E-commerce Storefront"));

  console.log(
    `[${label}] target=${targetId} client=${clientId} pattern=${pattern} rps=${rps} ` +
      `duration=${durationSeconds}s failRate=${failRate}`,
  );

  const stats = { sent: 0, allowed: 0, limited: 0, errors: 0, latencyTotal: 0 };
  const deadline = Date.now() + durationSeconds * 1000;
  let second = 0;

  while (Date.now() < deadline) {
    const targetRps = rateForPattern(pattern, second, rps, durationSeconds);
    const count = Math.max(1, Math.round(targetRps));
    const spacing = Math.max(1, Math.floor(1000 / count));

    for (let i = 0; i < count && Date.now() < deadline; i += 1) {
      const fail = failRate > 0 && Math.random() < failRate;
      const result = await sendGatewayRequest({ gatewayUrl, targetId, clientId, fail });
      stats.sent += 1;
      stats.latencyTotal += result.latencyMs;
      if (result.status === 429) {
        stats.limited += 1;
      } else if (result.status >= 500 || result.status === 0) {
        stats.errors += 1;
      } else {
        stats.allowed += 1;
      }
      await sleep(spacing);
    }

    second += 1;
    if (second % 5 === 0) {
      const avg = stats.sent ? Math.round(stats.latencyTotal / stats.sent) : 0;
      console.log(
        `[${label}] t+${second}s sent=${stats.sent} allowed=${stats.allowed} ` +
          `429=${stats.limited} errors=${stats.errors} avgLatency=${avg}ms`,
      );
    }
  }

  const avg = stats.sent ? Math.round(stats.latencyTotal / stats.sent) : 0;
  console.log(
    `[${label}] done sent=${stats.sent} allowed=${stats.allowed} ` +
      `429=${stats.limited} errors=${stats.errors} avgLatency=${avg}ms`,
  );
  return stats;
}
