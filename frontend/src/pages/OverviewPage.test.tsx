import { QueryClient, QueryClientProvider } from "@tanstack/react-query";
import { render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import type { DashboardData } from "../hooks/useDashboardData";
import {
  decisionLogFixture,
  demoSceneFixture,
  gatewayAdaptiveFixture,
  historyFixture,
  metricsFixture,
  statusFixture,
} from "../test/fixtures";

vi.mock("../hooks/useDashboardData", () => ({
  POLLING: {
    metricsMs: 5_000,
    statusMs: 5_000,
    gatewayAdaptiveMs: 3_000,
    decisionLogMs: 3_000,
    demoSceneMs: 3_000,
    systemStatusMs: 10_000,
    historyMs: 10_000,
    healthMs: 10_000,
    staleAfterMs: 15_000,
  },
  useDashboardData: vi.fn(),
}));

import { useDashboardData } from "../hooks/useDashboardData";
import { OverviewPage } from "./OverviewPage";

const mockedUseDashboardData = vi.mocked(useDashboardData);

function queryResult<T>(
  data: T | undefined,
  overrides: Record<string, unknown> = {},
) {
  return {
    data,
    error: null,
    isError: false,
    isPending: false,
    isSuccess: data !== undefined,
    isFetching: false,
    dataUpdatedAt: Date.now(),
    refetch: vi.fn(),
    ...overrides,
  };
}

function dashboardData(
  overrides: Record<string, unknown> = {},
): DashboardData {
  return {
    metricsQuery: queryResult(metricsFixture()),
    statusQuery: queryResult(statusFixture()),
    gatewayAdaptiveQuery: queryResult(gatewayAdaptiveFixture()),
    decisionLogQuery: queryResult(decisionLogFixture()),
    demoSceneQuery: queryResult(demoSceneFixture()),
    historyQuery: queryResult(historyFixture()),
    healthQuery: queryResult(undefined),
    trafficHistory: [],
    decisionHistory: [],
    anomalyHistory: [],
    limitHistory: [],
    ...overrides,
  } as unknown as DashboardData;
}

function renderOverview() {
  const queryClient = new QueryClient({ defaultOptions: { queries: { retry: false } } });
  return render(
    <QueryClientProvider client={queryClient}>
      <OverviewPage />
    </QueryClientProvider>,
  );
}

describe("OverviewPage", () => {
  beforeEach(() => {
    mockedUseDashboardData.mockReset();
  });

  it("shows the clean target name, big limit, ML badge, rates, live counts and persisted decisions", () => {
    mockedUseDashboardData.mockReturnValue(dashboardData());

    renderOverview();

    expect(screen.getByRole("button", { name: "Orders API" })).toBeInTheDocument();
    expect(screen.getByTestId("current-limit")).toHaveTextContent("5");
    expect(screen.getByTestId("ml-score")).toHaveTextContent("0.55");
    expect(screen.getByTestId("current-rps")).toHaveTextContent("0.07 req/s");
    expect(screen.getByTestId("ewma-rps")).toHaveTextContent("0.02 req/s");
    expect(screen.getByText(/Base limit/)).toBeInTheDocument();
    expect(screen.getByText("Normal traffic")).toBeInTheDocument();
    expect(screen.getByText("Legit burst (low error)")).toBeInTheDocument();
    expect(screen.getByText("Flood attack")).toBeInTheDocument();
    expect(screen.getByText("Idle / recovery")).toBeInTheDocument();
    expect(screen.getAllByText("Limit should stay or rise; ML: normal")).toHaveLength(2);
    expect(screen.getByText("Recent decisions")).toBeInTheDocument();
    expect(screen.getByText("Idle window: limit returns toward initial limit")).toBeInTheDocument();
    expect(screen.getByText("mobile-app")).toBeInTheDocument();
    expect(screen.getByText("suspicious-client")).toBeInTheDocument();
  });

  it("keeps the demo dashboard available when the gateway adaptive endpoint fails", () => {
    mockedUseDashboardData.mockReturnValue(
      dashboardData({
        gatewayAdaptiveQuery: queryResult(undefined, {
          isError: true,
          error: new Error("gateway adaptive unavailable"),
        }),
      }),
    );

    renderOverview();

    expect(screen.getByText("Backend offline")).toBeInTheDocument();
  });
});
