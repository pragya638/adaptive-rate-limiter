import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  AlertTriangle,
  ArrowUpRight,
  Clock3,
  Gauge,
  ShieldCheck,
  ShieldX,
} from "lucide-react";

import { api, apiErrorMessage } from "../api/client";
import { AllowedRejectedChart } from "../components/charts/AllowedRejectedChart";
import { ErrorRateChart } from "../components/charts/ErrorRateChart";
import { RejectionRateChart } from "../components/charts/RejectionRateChart";
import { TrafficTrendChart } from "../components/charts/TrafficTrendChart";
import { CsvExportButton } from "../components/dashboard/CsvExportButton";
import { HistoryNotice } from "../components/dashboard/HistoryNotice";
import { HistoryRangeToolbar } from "../components/dashboard/HistoryRangeToolbar";
import { StaleDataBanner } from "../components/dashboard/StaleDataBanner";
import { Badge } from "../components/ui/Badge";
import { EmptyState } from "../components/ui/EmptyState";
import { ErrorState } from "../components/ui/ErrorState";
import { LoadingState } from "../components/ui/LoadingState";
import { MetricCard } from "../components/ui/MetricCard";
import { Notice } from "../components/ui/Notice";
import { PageHeader } from "../components/ui/PageHeader";
import { SectionCard } from "../components/ui/SectionCard";
import { useDashboardData } from "../hooks/useDashboardData";
import { useFilteredHistory } from "../hooks/useHistoryRange";
import { trafficCsv } from "../lib/csv";
import {
  formatDateTime,
  formatDecimal,
  formatInteger,
  formatPercent,
  formatRate,
} from "../lib/format";

export function TrafficPage() {
  const {
    metricsQuery,
    gatewayAdaptiveQuery,
    decisionLogQuery,
    historyQuery,
    historyData,
  } = useDashboardData();
  const telemetryQuery = useQuery({
    queryKey: ["gateway-telemetry"],
    queryFn: ({ signal }) => api.gatewayTelemetry(signal),
    refetchInterval: 3_000,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: true,
    staleTime: 2_000,
    retry: 1,
  });
  const range = useFilteredHistory(historyData);
  const metrics = metricsQuery.data;
  const gatewayTargets = gatewayAdaptiveQuery.data?.targets ?? [];
  const gatewayTelemetry = telemetryQuery.data;
  const decisionLog = decisionLogQuery.data ?? [];
  const gatewayRps = gatewayTargets.length > 0
    ? gatewayTargets.reduce((sum, target) => sum + target.currentRequestRatePerSecond, 0)
    : gatewayTelemetry?.currentRequestsPerSecond ?? 0;
  const gatewayEwma = gatewayTargets.reduce(
    (sum, target) => sum + target.ewmaRequestRatePerSecond,
    0,
  );
  const gatewayAllowed = gatewayTelemetry?.allowedRequests ?? 0;
  const gatewayBlocked = gatewayTelemetry?.rejectedRequests ?? 0;
  const gatewayTotal = gatewayTelemetry?.totalRequests ?? 0;
  const gatewayRejectionOverall =
    gatewayTotal > 0 ? gatewayBlocked / gatewayTotal : null;
  const latestDecisionsByTarget = new Map(
    decisionLog.map((entry) => [entry.targetId, entry]),
  );
  const latestWindowRejection =
    gatewayTargets.length > 0
      ? Math.max(
          ...gatewayTargets.map(
            (target) =>
              latestDecisionsByTarget.get(target.targetId)?.rejectionRate ??
              target.windowRejectionRate ??
              0,
          ),
        )
      : null;
  const latestWindowAt = gatewayTargets
    .map((target) => target.lastEvaluatedAt)
    .filter((value): value is string => Boolean(value))
    .sort()
    .at(-1) ?? null;
  const trafficHistory = range.points.traffic;
  const rawTraffic = range.filteredHistory?.traffic ?? [];
  const recentWindows = [...trafficHistory].reverse();
  const totalTraffic = historyData?.traffic.length ?? 0;
  const rangeHasNoData =
    range.isFiltered && totalTraffic > 0 && trafficHistory.length === 0;
  const emptyTitle = rangeHasNoData
    ? "No traffic windows in the selected range"
    : undefined;
  const emptyDescription = rangeHasNoData
    ? "Widen the time range or wait for the backend to publish another completed window."
    : undefined;

  if (metricsQuery.isPending) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="Operations"
          title="Live Traffic"
          description="Live polling of completed monitoring windows, request rates, limiter outcomes, and error ratios reported by the backend."
        />
        <LoadingState />
      </div>
    );
  }

  if (metricsQuery.isError && !metrics) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="Operations"
          title="Live Traffic"
          description="Live polling of completed monitoring windows, request rates, limiter outcomes, and error ratios reported by the backend."
        />
        <ErrorState
          title="Traffic metrics unavailable"
          message={apiErrorMessage(metricsQuery.error)}
          onRetry={() => void metricsQuery.refetch()}
          isRetrying={metricsQuery.isFetching}
        />
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <PageHeader
        eyebrow="Operations"
        title="Live Traffic"
        description="Gateway demo traffic updates here when you run a scene. Global limiter numbers are in a separate section below."
      />

      <SectionCard
        title="Gateway traffic (updates with demo scenes)"
        description="Live values from /api/gateway/adaptive, /api/gateway/telemetry, and the gateway decision log."
        actions={<Badge tone="info" dot>Gateway /gateway/**</Badge>}
      >
        <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-5">
          <MetricCard
            label="Gateway current RPS"
            value={formatRate(gatewayRps)}
            helper="Across gateway targets"
            icon={Activity}
            tone="brand"
          />
          <MetricCard
            label="Gateway EWMA RPS"
            value={formatRate(gatewayEwma)}
            helper="Smoothed rate across targets"
            icon={Gauge}
            tone="violet"
          />
          <MetricCard
            label="Gateway allowed"
            value={formatInteger(gatewayAllowed)}
            helper="Requests recorded"
            icon={ShieldCheck}
            tone="emerald"
          />
          <MetricCard
            label="Gateway blocked (429)"
            value={formatInteger(gatewayBlocked)}
            helper="Requests recorded"
            icon={ShieldX}
            tone="rose"
          />
          <MetricCard
            label="Gateway rejection %"
            value={formatPercent(latestWindowRejection ?? gatewayRejectionOverall)}
            helper={`Last completed 30s window${latestWindowAt ? ` · ${new Date(latestWindowAt).toLocaleTimeString([], { hour: "numeric", minute: "2-digit", second: "2-digit" })}` : ""}; overall ${formatPercent(gatewayRejectionOverall)}`}
            icon={AlertTriangle}
            tone="amber"
          />
        </div>
        <div className="table-shell mt-4 overflow-x-auto">
          <table className="data-table">
            <caption className="sr-only">Gateway traffic by target</caption>
            <thead>
              <tr>
                <th scope="col">Target</th>
                <th scope="col">Current RPS</th>
                <th scope="col">EWMA RPS</th>
                <th scope="col">Last window requests</th>
                <th scope="col">Error %</th>
                <th scope="col">Rejection %</th>
                <th scope="col">Updated</th>
              </tr>
            </thead>
            <tbody>
              {gatewayTargets.map((target) => {
                const latest = latestDecisionsByTarget.get(target.targetId);
                return (
                  <tr key={target.targetId}>
                    <td>{target.targetName ?? `Target ${target.targetId}`}</td>
                    <td className="font-mono text-xs">{formatRate(target.currentRequestRatePerSecond)}</td>
                    <td className="font-mono text-xs">{formatRate(target.ewmaRequestRatePerSecond)}</td>
                    <td className="font-mono text-xs">{formatInteger(target.lastWindowRequests)}</td>
                    <td className="font-mono text-xs">{formatPercent(latest?.errorRate ?? target.windowErrorRate)}</td>
                    <td className="font-mono text-xs">{formatPercent(latest?.rejectionRate ?? target.windowRejectionRate ?? 0)}</td>
                    <td className="font-mono text-xs">{formatDateTime(target.lastEvaluatedAt)}</td>
                  </tr>
                );
              })}
            </tbody>
          </table>
        </div>
      </SectionCard>

      <div className="border-t border-slate-200 pt-6">
        <Notice tone="info" title="Global limiter (/api/**) — separate from gateway demo">
          These numbers come from the global limiter on /api/**. Guided demo
          scenes use the gateway path (/gateway/**) and are shown above and on
          Overview / API Activity. The two systems keep separate counters.
        </Notice>
      </div>

      <StaleDataBanner
        dataUpdatedAt={metricsQuery.dataUpdatedAt}
        isError={metricsQuery.isError}
      />

      <HistoryRangeToolbar
        range={range.range}
        onRangeChange={range.setRange}
        rangeLabel={range.label}
        visibleCount={trafficHistory.length}
        totalCount={totalTraffic}
        itemLabel="traffic windows"
      >
        <CsvExportButton
          filename="traffic-history.csv"
          csv={trafficCsv(rawTraffic)}
          label="Export traffic CSV"
          disabled={rawTraffic.length === 0}
        />
      </HistoryRangeToolbar>

      <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-3">
        <MetricCard
          label="Current request rate"
          value={formatRate(metrics?.currentRequestRate)}
          helper="Last completed monitoring window"
          icon={Activity}
          tone="brand"
        />
        <MetricCard
          label="Smoothed request rate"
          value={formatRate(metrics?.ewmaRequestRate)}
          helper="Average across recent windows (EWMA)"
          icon={Gauge}
          tone="violet"
        />
        <MetricCard
          label="Window requests"
          value={formatInteger(metrics?.windowRequestCount)}
          helper={`Window sequence ${formatInteger(metrics?.windowSequence)}`}
          icon={Clock3}
          tone="slate"
        />
        <MetricCard
          label="Allowed"
          value={formatInteger(metrics?.allowedRequests)}
          helper="Total since restart"
          icon={ShieldCheck}
          tone="emerald"
        />
        <MetricCard
          label="Rate-limited (429)"
          value={formatInteger(metrics?.rejectedRequests)}
          helper="Total since restart"
          icon={ShieldX}
          tone="rose"
        />
        <MetricCard
          label="Error rate (total since restart)"
          value={formatPercent(metrics?.errorRate)}
          helper="Includes rate-limit 429 responses"
          icon={AlertTriangle}
          tone="amber"
        />
      </div>

      <div className="grid gap-4 xl:grid-cols-2">
        <SectionCard
          title="Request rate and EWMA trend"
          description="Current request rate compared with the EWMA across completed windows."
        >
          <TrafficTrendChart
            data={trafficHistory}
            emptyTitle={emptyTitle}
            emptyDescription={emptyDescription}
          />
        </SectionCard>

        <SectionCard
          title="Error-rate trends"
          description="Per-window client/server error rate (excludes 429) alongside total since restart (includes 429) at each window end."
        >
          <ErrorRateChart
            data={trafficHistory}
            emptyTitle={emptyTitle}
            emptyDescription={emptyDescription}
          />
        </SectionCard>

        <SectionCard
          title="Allowed vs rejected requests"
          description="Limiter outcomes for each completed window in the selected range."
        >
          <AllowedRejectedChart
            data={trafficHistory}
            emptyTitle={emptyTitle}
            emptyDescription={emptyDescription}
          />
        </SectionCard>

        <SectionCard
          title="Request rejection rate"
          description="429 responses divided by all limiter outcomes recorded for the window."
        >
          <RejectionRateChart
            data={trafficHistory}
            emptyTitle={emptyTitle}
            emptyDescription={emptyDescription}
          />
        </SectionCard>
      </div>

      <SectionCard
        title="Observed monitoring windows"
        description="Every retained window in the selected range, newest first. Timestamps are backend-reported."
        noBodyPadding
      >
        {recentWindows.length === 0 ? (
          <div className="p-5 sm:p-6">
            <EmptyState
              icon={<ArrowUpRight aria-hidden="true" className="h-5 w-5" />}
              title={emptyTitle ?? "No completed windows observed yet"}
              description={
                emptyDescription ??
                "A new row appears when the next monitoring window completes."
              }
            />
          </div>
        ) : (
          <div className="table-shell max-h-[32rem] overflow-y-auto">
            <table className="data-table">
              <caption className="sr-only">
                Traffic windows in the selected time range
              </caption>
              <thead className="sticky top-0 z-10">
                <tr>
                  <th scope="col">Window end</th>
                  <th scope="col">Requests</th>
                  <th scope="col">Allowed</th>
                  <th scope="col">429s</th>
                  <th scope="col">Client error</th>
                  <th scope="col">Error total since restart</th>
                  <th scope="col">Rate</th>
                  <th scope="col">EWMA</th>
                </tr>
              </thead>
              <tbody>
                {recentWindows.map((window) => (
                  <tr key={`${window.windowSequence}-${window.windowEnd}`}>
                    <td>
                      <div className="font-medium text-slate-800">
                        {formatDateTime(window.windowEnd)}
                      </div>
                      <div className="text-[11px] text-slate-400">
                        Sequence {formatInteger(window.windowSequence)}
                      </div>
                    </td>
                    <td>{formatInteger(window.requestCount)}</td>
                    <td className="text-emerald-700">
                      {formatInteger(window.allowedRequests)}
                    </td>
                    <td className="text-rose-700">
                      {formatInteger(window.rejectedRequests)}
                    </td>
                    <td>{formatPercent(window.clientErrorRate)}</td>
                    <td>{formatPercent(window.errorRate)}</td>
                    <td>{formatRate(window.requestRate)}</td>
                    <td>{formatDecimal(window.ewmaRequestRate)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </SectionCard>

      <HistoryNotice historyQuery={historyQuery} />
    </div>
  );
}
