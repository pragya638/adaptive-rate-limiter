import { render, screen } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import type { DashboardData } from "../hooks/useDashboardData";
import {
  gatewayAdaptiveFixture,
  historyFixture,
  metricsFixture,
  statusFixture,
} from "../test/fixtures";

vi.mock("../hooks/useDashboardData", () => ({
  POLLING: {
    metricsMs: 5_000,
    statusMs: 5_000,
    gatewayAdaptiveMs: 10_000,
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
    historyQuery: queryResult(historyFixture()),
    healthQuery: queryResult(undefined),
    trafficHistory: [],
    decisionHistory: [],
    anomalyHistory: [],
    limitHistory: [],
    ...overrides,
  } as unknown as DashboardData;
}

describe("OverviewPage", () => {
  beforeEach(() => {
    mockedUseDashboardData.mockReset();
  });

  it("shows global and gateway limits separately with the latest backend decision", () => {
    mockedUseDashboardData.mockReturnValue(dashboardData());

    render(<OverviewPage />);

    expect(screen.getByText("Global adaptive limit")).toBeInTheDocument();
    expect(screen.getByText("40 / window")).toBeInTheDocument();
    expect(screen.getByText("Gateway adaptive status")).toBeInTheDocument();
    expect(screen.getByText(/Gateway effective limit/)).toBeInTheDocument();
    expect(screen.getByText("Initial / static limit")).toBeInTheDocument();
    expect(screen.getByText("Latest gateway adaptive decision")).toBeInTheDocument();
    expect(
      screen.getByText(
        "Traffic stayed calm below the target range for the recovery window.",
      ),
    ).toBeInTheDocument();
    expect(screen.getByText("0.55")).toBeInTheDocument();
    expect(screen.getByText("Falling")).toBeInTheDocument();
  });

  it("keeps the overview available when the gateway adaptive endpoint fails", () => {
    mockedUseDashboardData.mockReturnValue(
      dashboardData({
        gatewayAdaptiveQuery: queryResult(undefined, {
          isError: true,
          error: new Error("gateway adaptive unavailable"),
        }),
      }),
    );

    render(<OverviewPage />);

    expect(
      screen.getByText("Gateway adaptive status unavailable"),
    ).toBeInTheDocument();
    expect(screen.getByText("Global adaptive limit")).toBeInTheDocument();
    expect(screen.getByText("Traffic rate")).toBeInTheDocument();
  });
});
