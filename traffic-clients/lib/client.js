/**
 * Thin gateway client. Sends one request through the public gateway path
 * (`/gateway/{targetId}/...`) with a client identity header, mirroring how a
 * real external consumer authenticates.
 */

const DEFAULT_TIMEOUT_MS = 10_000;

export async function fetchTargets(gatewayUrl) {
  const res = await fetch(`${gatewayUrl}/api/apis`, {
    headers: { Accept: "application/json" },
  });
  if (!res.ok) {
    throw new Error(`GET /api/apis failed with HTTP ${res.status}`);
  }
  return res.json();
}

export async function resolveTargetId(gatewayUrl, name) {
  const targets = await fetchTargets(gatewayUrl);
  const match =
    targets.find((target) => target.name === name) ??
    targets.find((target) => target.name?.includes(name));
  if (!match) {
    throw new Error(
      `target '${name}' is not registered; start the backend with DEMO_SEED_TARGETS=true`,
    );
  }
  return match.id;
}

/**
 * @param {object} options
 * @param {string} options.gatewayUrl
 * @param {number} options.targetId
 * @param {string} options.clientId
 * @param {string} [options.path]
 * @param {boolean} [options.fail] inject an upstream 500 via X-Demo-Fail
 * @returns {Promise<{status:number, latencyMs:number, ok:boolean, error:string|null}>}
 */
export async function sendGatewayRequest({
  gatewayUrl,
  targetId,
  clientId,
  path = "",
  fail = false,
}) {
  const suffix =
    path === "" ? "" : path.startsWith("/") ? path : `/${path}`;
  const url = `${gatewayUrl}/gateway/${targetId}${suffix}`;
  const startedAt = performance.now();
  const headers = {
    Accept: "application/json",
    "X-Client-Id": clientId,
  };
  if (fail) {
    headers["X-Demo-Fail"] = "true";
  }
  try {
    const res = await fetch(url, {
      method: "GET",
      headers,
      signal: AbortSignal.timeout(DEFAULT_TIMEOUT_MS),
    });
    await res.arrayBuffer();
    return {
      status: res.status,
      latencyMs: Math.round(performance.now() - startedAt),
      ok: res.ok,
      error: null,
    };
  } catch (error) {
    return {
      status: 0,
      latencyMs: Math.round(performance.now() - startedAt),
      ok: false,
      error: error?.name ?? "request-failed",
    };
  }
}
