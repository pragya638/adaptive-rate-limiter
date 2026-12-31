import type {
  AdaptiveStatus,
  DashboardHistory,
  DemoResponse,
  DemoSceneStatus,
  GatewayAdaptiveStatus,
  GatewayDecisionLogEntry,
  GatewayRequestPage,
  GatewayTelemetrySnapshot,
  HealthStatus,
  MlHealth,
  SystemStatus,
  TrafficMetrics,
} from "./types";

const API_BASE = (import.meta.env.VITE_API_BASE_URL ?? "").replace(/\/+$/, "");
const ML_HEALTH_URL = import.meta.env.VITE_ML_HEALTH_URL || "/ml/health";
const API_KEY_HEADER = import.meta.env.VITE_API_KEY_HEADER || "X-API-Key";
const REQUEST_TIMEOUT_MS = 8_000;

export class ApiError extends Error {
  readonly status: number | null;
  readonly url: string;

  constructor(message: string, url: string, status: number | null = null) {
    super(message);
    this.name = "ApiError";
    this.url = url;
    this.status = status;
  }
}

export function apiErrorMessage(error: unknown): string {
  if (error instanceof ApiError) {
    if (error.status !== null) {
      return `Request failed with HTTP ${error.status}.`;
    }
    if (error.name === "AbortError") {
      return "The request timed out before the backend responded.";
    }
    return "The backend could not be reached.";
  }
  if (error instanceof Error && error.name === "AbortError") {
    return "The request timed out before the backend responded.";
  }
  return "An unexpected error occurred while contacting the backend.";
}

async function requestJson<T>(
  url: string,
  signal?: AbortSignal,
  timeoutMs = REQUEST_TIMEOUT_MS,
): Promise<T> {
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), timeoutMs);

  const forwardAbort = () => controller.abort();
  signal?.addEventListener("abort", forwardAbort, { once: true });

  try {
    const response = await fetch(url, {
      method: "GET",
      headers: { Accept: "application/json" },
      cache: "no-store",
      signal: controller.signal,
    });

    if (!response.ok) {
      throw new ApiError(
        `Request failed with HTTP ${response.status}`,
        url,
        response.status,
      );
    }

    try {
      return (await response.json()) as T;
    } catch {
      throw new ApiError("The backend returned an invalid JSON response.", url);
    }
  } catch (error) {
    if (error instanceof ApiError) {
      throw error;
    }
    if (error instanceof DOMException && error.name === "AbortError") {
      throw new ApiError("Request timed out.", url);
    }
    throw new ApiError("Network request failed.", url);
  } finally {
    window.clearTimeout(timeout);
    signal?.removeEventListener("abort", forwardAbort);
  }
}

function readHeader(response: Response, name: string): string | null {
  const value = response.headers.get(name);
  return value && value.trim() ? value : null;
}

async function requestPostJson<T>(url: string, body: unknown): Promise<T> {
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);

  try {
    const response = await fetch(url, {
      method: "POST",
      headers: { Accept: "application/json", "Content-Type": "application/json" },
      cache: "no-store",
      body: JSON.stringify(body),
      signal: controller.signal,
    });

    if (!response.ok) {
      throw new ApiError(`Request failed with HTTP ${response.status}`, url, response.status);
    }

    try {
      return (await response.json()) as T;
    } catch {
      throw new ApiError("The backend returned an invalid JSON response.", url);
    }
  } catch (error) {
    if (error instanceof ApiError) {
      throw error;
    }
    if (error instanceof DOMException && error.name === "AbortError") {
      throw new ApiError("Request timed out.", url);
    }
    throw new ApiError("Network request failed.", url);
  } finally {
    window.clearTimeout(timeout);
  }
}

async function requestGateway(
  targetId: number,
  clientId: string,
  apiKey: string,
  signal?: AbortSignal,
  timeoutMs = REQUEST_TIMEOUT_MS,
): Promise<DemoResponse> {
  const safeTargetId = Number.isInteger(targetId) && targetId > 0 ? targetId : 1;
  const url = `${API_BASE}/gateway/${safeTargetId}/`;
  const controller = new AbortController();
  const timeout = window.setTimeout(() => controller.abort(), timeoutMs);

  const forwardAbort = () => controller.abort();
  signal?.addEventListener("abort", forwardAbort, { once: true });

  const headers: Record<string, string> = {
    Accept: "application/json",
    "X-Client-Id": clientId,
  };
  if (apiKey) {
    headers[API_KEY_HEADER] = apiKey;
  }

  const startedAt = performance.now();

  try {
    const response = await fetch(url, {
      method: "GET",
      headers,
      cache: "no-store",
      signal: controller.signal,
    });
    const body = await response.text();

    return {
      status: response.status,
      statusText: response.statusText,
      ok: response.ok,
      body,
      contentType: readHeader(response, "content-type"),
      latencyMs: performance.now() - startedAt,
      rateLimitLimit: readHeader(response, "x-ratelimit-limit"),
      rateLimitRemaining: readHeader(response, "x-ratelimit-remaining"),
      retryAfter: readHeader(response, "retry-after"),
    };
  } catch (error) {
    if (error instanceof ApiError) {
      throw error;
    }
    if (error instanceof DOMException && error.name === "AbortError") {
      throw new ApiError("Request timed out.", url);
    }
    throw new ApiError("Network request failed.", url);
  } finally {
    window.clearTimeout(timeout);
    signal?.removeEventListener("abort", forwardAbort);
  }
}

export const api = {
  health: (signal?: AbortSignal) =>
    requestJson<HealthStatus>(`${API_BASE}/api/health`, signal),
  metrics: (signal?: AbortSignal) =>
    requestJson<TrafficMetrics>(`${API_BASE}/api/metrics`, signal),
  adaptiveStatus: (signal?: AbortSignal) =>
    requestJson<AdaptiveStatus>(`${API_BASE}/api/adaptive/status`, signal),
  systemStatus: (signal?: AbortSignal) =>
    requestJson<SystemStatus>(`${API_BASE}/api/system-status`, signal),
  history: (signal?: AbortSignal) =>
    requestJson<DashboardHistory>(`${API_BASE}/api/history`, signal),
  gatewayTelemetry: (signal?: AbortSignal) =>
    requestJson<GatewayTelemetrySnapshot>(`${API_BASE}/api/gateway/telemetry`, signal),
  gatewayRequests: (page: number, size: number, signal?: AbortSignal) =>
    requestJson<GatewayRequestPage>(
      `${API_BASE}/api/gateway/requests?page=${page}&size=${size}`,
      signal,
    ),
  gatewayAdaptiveStatus: (signal?: AbortSignal) =>
    requestJson<GatewayAdaptiveStatus>(`${API_BASE}/api/gateway/adaptive`, signal),
  gatewayDecisions: (targetId?: number, limit = 50, signal?: AbortSignal) =>
    requestJson<GatewayDecisionLogEntry[]>(
      `${API_BASE}/api/gateway/decisions?limit=${limit}${targetId ? `&targetId=${targetId}` : ""}`,
      signal,
    ),
  demoSceneStatus: (signal?: AbortSignal) =>
    requestJson<DemoSceneStatus>(`${API_BASE}/api/gateway/demo-scenes`, signal),
  startDemoScene: (scene: string, targetId: number) =>
    requestPostJson<DemoSceneStatus>(`${API_BASE}/api/gateway/demo-scenes/start`, {
      scene,
      targetId,
    }),
  stopDemoScene: () =>
    requestPostJson<DemoSceneStatus>(`${API_BASE}/api/gateway/demo-scenes/stop`, {}),
  mlHealth: (signal?: AbortSignal) =>
    requestJson<MlHealth>(ML_HEALTH_URL, signal, 5_000),
  gatewayRequest: (targetId: number, clientId: string, apiKey = "", signal?: AbortSignal) =>
    requestGateway(targetId, clientId, apiKey, signal),
};
