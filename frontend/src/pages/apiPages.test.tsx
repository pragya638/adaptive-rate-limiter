import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";
import type { ReactElement } from "react";

import type { GatewayRequestPage, GatewayTelemetrySnapshot } from "../api/types";
import { navigationGroups } from "../components/layout/navigation";
import type { DashboardData } from "../hooks/useDashboardData";
import {
  gatewayAdaptiveFixture,
  historyFixture,
  metricsFixture,
  statusFixture,
  systemStatusFixture,
} from "../test/fixtures";

const mocks = vi.hoisted(() => ({
  gatewayTelemetry: vi.fn(),
  gatewayRequests: vi.fn(),
}));

vi.mock("../api/client", async (importOriginal) => {
  const actual = await importOriginal<typeof import("../api/client")>();
  return {
    ...actual,
    api: {
      ...actual.api,
      gatewayTelemetry: mocks.gatewayTelemetry,
      gatewayRequests: mocks.gatewayRequests,
    },
  };
});

vi.mock("../hooks/useDashboardData", () => ({
  useDashboardData: vi.fn(),
}));

import { useDashboardData } from "../hooks/useDashboardData";
import { ApiActivityPage } from "./ApiActivityPage";
import { ApiServicesPage } from "./ApiServicesPage";

const mockedUseDashboardData = vi.mocked(useDashboardData);

function queryResult<T>(data: T) {
  return {
    data,
    error: null,
    isError: false,
    isPending: false,
    isSuccess: true,
    isFetching: false,
    dataUpdatedAt: Date.now(),
    refetch: vi.fn(),
  };
}

function dashboardData(): DashboardData {
  return {
    metricsQuery: queryResult(metricsFixture()),
    statusQuery: queryResult(statusFixture()),
    systemStatusQuery: queryResult(systemStatusFixture()),
    gatewayAdaptiveQuery: queryResult(gatewayAdaptiveFixture()),
    demoSceneQuery: queryResult({
      scene: null,
      running: false,
      targetId: null,
      targetName: null,
      startedAt: null,
      finishedAt: null,
      expected: null,
      targets: [{ id: 2, name: "Orders API" }],
      error: null,
      counts: {},
    }),
    historyQuery: queryResult(historyFixture()),
    healthQuery: queryResult({ status: "UP", service: "test", timestamp: "now" }),
    historyData: historyFixture(),
    trafficHistory: [],
    decisionHistory: [],
    anomalyHistory: [],
    limitHistory: [],
  } as unknown as DashboardData;
}

function telemetryFixture(): GatewayTelemetrySnapshot {
  return {
    totalRequests: 12,
    allowedRequests: 9,
    rejectedRequests: 2,
    errorRequests: 1,
    anomalyEvents: 1,
    currentRequestsPerSecond: 1.2,
    bufferedLogSize: 12,
    startedAt: "2026-01-01T00:00:00Z",
    generatedAt: "2026-01-01T00:01:00Z",
    sources: [
      {
        clientId: "smoke",
        applicationName: "Smoke Client",
        source: "LIVE_EXTERNAL_CLIENT",
        requests: 12,
        allowed: 9,
        rejected: 2,
        errors: 1,
        share: 1,
      },
    ],
    targets: [
      {
        targetId: 7,
        targetName: "Orders API",
        requests: 12,
        allowed: 9,
        rejected: 2,
        errors: 1,
      },
    ],
    endpoints: [
      {
        method: "GET",
        path: "/gateway/7/orders",
        requests: 12,
        rejected: 2,
      },
    ],
    recentAnomalies: [
      {
        sequence: 1,
        timestamp: "2026-01-01T00:00:30Z",
        targetId: 7,
        anomalyScore: 0.91,
        prediction: "Anomaly",
        currentRps: 2.5,
        errorRate: 0.4,
        action: "DECREASE_LIMIT",
      },
    ],
  };
}

function requestsFixture(): GatewayRequestPage {
  return {
    items: [
      {
        sequence: 12,
        timestamp: "2026-01-01T00:00:59Z",
        clientId: "smoke",
        applicationName: "Smoke Client",
        source: "LIVE_EXTERNAL_CLIENT",
        targetId: 7,
        targetName: "Orders API",
        method: "GET",
        path: "/gateway/7/orders",
        status: 200,
        latencyMs: 42,
        decision: "ALLOWED",
        anomaly: false,
        anomalyScore: 0.1,
        anomalyPrediction: "Normal",
        error: null,
        effectiveLimit: 5,
        remainingQuota: 4,
      },
    ],
    page: 0,
    size: 25,
    total: 12,
  };
}

function renderPage(ui: ReactElement) {
  const queryClient = new QueryClient({
    defaultOptions: { queries: { retry: false, gcTime: 0 } },
  });
  return render(
    <QueryClientProvider client={queryClient}>{ui}</QueryClientProvider>,
  );
}

describe("five-section dashboard navigation", () => {
  it("exposes exactly the required sections", () => {
    const items = navigationGroups.flatMap((group) => group.items);

    expect(items.map((item) => item.label)).toEqual([
      "Overview",
      "Live Traffic",
      "Anomaly Detection",
      "API Activity",
      "API Services",
    ]);
    expect(items.map((item) => item.path)).toEqual([
      "/overview",
      "/live-traffic",
      "/anomaly-detection",
      "/api-activity",
      "/api-services",
    ]);
  });
});

describe("gateway-backed dashboard pages", () => {
  beforeEach(() => {
    mocks.gatewayTelemetry.mockReset();
    mocks.gatewayRequests.mockReset();
    mockedUseDashboardData.mockReturnValue(dashboardData());
    mocks.gatewayTelemetry.mockResolvedValue(telemetryFixture());
    mocks.gatewayRequests.mockResolvedValue(requestsFixture());
  });

  it("renders real gateway activity without synthesizing traffic", async () => {
    renderPage(<ApiActivityPage />);

    expect(
      await screen.findByRole(
        "heading",
        { name: "Recent gateway requests" },
        { timeout: 5000 },
      ),
    ).toBeInTheDocument();
    expect(
      await screen.findByText("/gateway/7/orders", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(screen.getByRole("heading", { name: "Sources" })).toBeInTheDocument();
    expect(mocks.gatewayTelemetry).toHaveBeenCalled();
    expect(mocks.gatewayRequests).toHaveBeenCalledWith(0, 25, expect.anything());
  });

  it("renders observed services from telemetry only", async () => {
    renderPage(<ApiServicesPage />);

    expect(
      await screen.findByRole(
        "heading",
        { name: "Observed target services" },
        { timeout: 5000 },
      ),
    ).toBeInTheDocument();
    expect(
      await screen.findByText("Orders API", {}, { timeout: 5000 }),
    ).toBeInTheDocument();
    expect(
      screen.getByText(/does not call management endpoints/i),
    ).toBeInTheDocument();
  });
});
