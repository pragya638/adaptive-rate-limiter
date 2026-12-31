import { useState } from "react";
import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  AlertTriangle,
  ArrowLeft,
  ArrowRight,
  ShieldCheck,
  ShieldX,
} from "lucide-react";

import { api, apiErrorMessage } from "../api/client";
import { RequestTester } from "../components/rate-limiting/RequestTester";
import { EmptyState } from "../components/ui/EmptyState";
import { ErrorState } from "../components/ui/ErrorState";
import { LoadingState } from "../components/ui/LoadingState";
import { MetricCard } from "../components/ui/MetricCard";
import { Badge } from "../components/ui/Badge";
import { Notice } from "../components/ui/Notice";
import { PageHeader } from "../components/ui/PageHeader";
import { SectionCard } from "../components/ui/SectionCard";
import { useDashboardData } from "../hooks/useDashboardData";
import {
  formatDateTime,
  formatDecimal,
  formatInteger,
  formatPercent,
  formatRate,
  titleCase,
} from "../lib/format";

const POLLING_MS = 5_000;
const PAGE_SIZE = 25;

export function ApiActivityPage() {
  const [page, setPage] = useState(0);
  const { metricsQuery, demoSceneQuery } = useDashboardData();
  const telemetryQuery = useQuery({
    queryKey: ["gateway-telemetry"],
    queryFn: ({ signal }) => api.gatewayTelemetry(signal),
    refetchInterval: POLLING_MS,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: true,
    staleTime: POLLING_MS - 1_000,
    retry: 1,
  });
  const requestsQuery = useQuery({
    queryKey: ["gateway-requests", page],
    queryFn: ({ signal }) => api.gatewayRequests(page, PAGE_SIZE, signal),
    refetchInterval: POLLING_MS,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: true,
    staleTime: POLLING_MS - 1_000,
    retry: 1,
  });

  const telemetry = telemetryQuery.data;
  const requests = requestsQuery.data;

  const refetchAll = () => {
    void telemetryQuery.refetch();
    void requestsQuery.refetch();
    void metricsQuery.refetch();
  };

  if (telemetryQuery.isPending && requestsQuery.isPending) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="APIs"
          title="API Activity"
          description="Real inbound gateway requests, source activity, and anomaly events reported by the backend."
        />
        <LoadingState />
      </div>
    );
  }

  if (
    (telemetryQuery.isError && !telemetry) ||
    (requestsQuery.isError && !requests)
  ) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="APIs"
          title="API Activity"
          description="Real inbound gateway requests, source activity, and anomaly events reported by the backend."
        />
        <ErrorState
          title="Gateway telemetry unavailable"
          message={apiErrorMessage(telemetryQuery.error ?? requestsQuery.error)}
          onRetry={refetchAll}
          isRetrying={telemetryQuery.isFetching || requestsQuery.isFetching}
        />
      </div>
    );
  }

  return (
    <div className="space-y-6">
      <PageHeader
        eyebrow="APIs"
        title="API Activity"
        description="Real inbound gateway requests, source activity, and anomaly events reported by the backend. Every row comes from an observed /gateway/** request."
        actions={<Badge tone="info">Server telemetry</Badge>}
      />

      <p className="text-sm leading-6 text-slate-600">
        This page proves an external client can call the gateway with its own ID
        and key, and shows every request that passed through.
      </p>

      <Notice tone="info" title="Traffic provenance">
        Only requests routed through the gateway appear here. Dashboard polling
        and manual limiter checks use separate paths and do not create gateway
        traffic.
      </Notice>

      {telemetry ? (
        <div className="grid gap-4 sm:grid-cols-2 lg:grid-cols-3">
          <MetricCard
            label="Gateway requests"
            value={formatInteger(telemetry.totalRequests)}
            helper={`${formatInteger(telemetry.bufferedLogSize)} requests recorded`}
            icon={Activity}
            tone="brand"
            className="h-full"
          />
          <MetricCard
            label="Allowed"
            value={formatInteger(telemetry.allowedRequests)}
            helper="Gateway decisions allowing the request"
            icon={ShieldCheck}
            tone="emerald"
            className="h-full"
          />
          <MetricCard
            label="Rejected"
            value={formatInteger(telemetry.rejectedRequests)}
            helper="Gateway decisions emitting 429"
            icon={ShieldX}
            tone="amber"
            className="h-full"
          />
          <MetricCard
            label="Errors"
            value={formatInteger(telemetry.errorRequests)}
            helper="Gateway decisions that errored"
            icon={AlertTriangle}
            tone="amber"
            className="h-full"
          />
          <MetricCard
            label="Current gateway rate"
            value={formatRate(telemetry.currentRequestsPerSecond)}
            helper="Backend-calculated 10-second window"
            icon={Activity}
            tone="violet"
            className="h-full"
          />
          <MetricCard
            label="Anomaly events"
            value={formatInteger(telemetry.anomalyEvents)}
            helper="ML results recorded for gateway targets"
            icon={AlertTriangle}
            tone="amber"
            className="h-full"
          />
        </div>
      ) : null}

      <RequestTester
        targets={demoSceneQuery.data?.targets}
        onRunComplete={refetchAll}
      />

      <SectionCard
        title="Recent gateway requests"
        description="Newest gateway requests with their status, decision, latency, and anomaly results."
        actions={
          <Badge tone="neutral">
            {formatInteger(requests?.total ?? 0)} requests recorded
          </Badge>
        }
        noBodyPadding
      >
        {!requests || requests.items.length === 0 ? (
          <div className="p-5 sm:p-6">
            <EmptyState
              icon={<Activity aria-hidden="true" className="h-5 w-5" />}
              title="No gateway requests observed"
              description="Requests routed through the gateway appear here as they are observed. Dashboard views do not generate synthetic entries."
            />
          </div>
        ) : (
          <div className="table-shell max-h-[32rem] overflow-y-auto">
            <table className="data-table">
              <caption className="sr-only">Recent gateway requests</caption>
              <thead className="sticky top-0 z-10">
                <tr>
                  <th scope="col">Observed</th>
                  <th scope="col">Client</th>
                  <th scope="col">Target</th>
                  <th scope="col">Request</th>
                  <th scope="col">Status</th>
                  <th scope="col">Decision</th>
                  <th scope="col">Limit / Remaining</th>
                  <th scope="col">Latency</th>
                  <th scope="col">Anomaly</th>
                </tr>
              </thead>
              <tbody>
                {requests.items.map((log) => (
                  <tr key={log.sequence}>
                    <td>
                      <div className="font-medium text-slate-800">
                        {formatDateTime(log.timestamp)}
                      </div>
                      <div className="text-[11px] text-slate-400">
                        #{formatInteger(log.sequence)}
                      </div>
                    </td>
                    <td>
                      <div className="font-medium text-slate-800">
                        {log.clientId}
                      </div>
                      <div className="text-[11px] text-slate-400">
                        {log.applicationName}
                      </div>
                    </td>
                    <td>{log.targetName ?? "-"}</td>
                    <td>
                      <span className="font-mono text-xs">{log.method}</span>{" "}
                      <span className="text-xs text-slate-500">{log.path}</span>
                    </td>
                    <td>{formatInteger(log.status)}</td>
                    <td>
                      <Badge
                        tone={
                          log.decision === "ALLOWED"
                            ? "success"
                            : log.decision === "REJECTED"
                              ? "danger"
                              : "warning"
                        }
                        dot
                      >
                        {titleCase(log.decision)}
                      </Badge>
                    </td>
                    <td className="font-mono text-xs">
                      {log.effectiveLimit === null && log.remainingQuota === null
                        ? "Unavailable"
                        : `${formatInteger(log.effectiveLimit ?? null)} / ${formatInteger(log.remainingQuota ?? null)}`}
                    </td>
                    <td className="font-mono text-xs">
                      {formatInteger(log.latencyMs)} ms
                    </td>
                    <td>
                      {log.anomaly ? (
                        <Badge tone="danger" dot>
                          Yes
                        </Badge>
                      ) : (
                        <span className="text-xs text-slate-500">
                          {log.anomalyScore === null
                            ? "Unavailable"
                            : "No"}
                        </span>
                      )}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        <div className="flex items-center justify-between gap-3 border-t border-slate-100 px-5 py-4 sm:px-6">
          <button
            type="button"
            onClick={() => setPage((current) => Math.max(0, current - 1))}
            disabled={page === 0}
            className="btn-secondary disabled:cursor-not-allowed disabled:opacity-50"
          >
            <ArrowLeft aria-hidden="true" className="h-4 w-4" />
            Previous
          </button>
          <span className="text-xs text-slate-500">Page {page + 1}</span>
          <button
            type="button"
            onClick={() => setPage((current) => current + 1)}
            disabled={
              !requests || (page + 1) * PAGE_SIZE >= requests.total
            }
            className="btn-secondary disabled:cursor-not-allowed disabled:opacity-50"
          >
            Next
            <ArrowRight aria-hidden="true" className="h-4 w-4" />
          </button>
        </div>
      </SectionCard>

      <div className="grid gap-4 xl:grid-cols-2">
        <SectionCard
          title="Sources"
          description="Client and source breakdown for recorded gateway requests."
          noBodyPadding
        >
          {!telemetry || telemetry.sources.length === 0 ? (
            <div className="p-5 sm:p-6">
              <EmptyState
                compact
                icon={<Activity aria-hidden="true" className="h-5 w-5" />}
                title="No sources observed"
                description="Source statistics appear after gateway requests are recorded."
              />
            </div>
          ) : (
            <div className="table-shell max-h-[24rem] overflow-y-auto">
              <table className="data-table">
                <caption className="sr-only">Gateway traffic sources</caption>
                <thead className="sticky top-0 z-10">
                  <tr>
                    <th scope="col">Client</th>
                    <th scope="col">Source</th>
                    <th scope="col">Requests</th>
                    <th scope="col">Share</th>
                  </tr>
                </thead>
                <tbody>
                  {telemetry.sources.map((source) => (
                    <tr
                      key={`${source.clientId}-${source.source}`}
                    >
                      <td>
                        <div className="font-medium text-slate-800">
                          {source.clientId}
                        </div>
                        <div className="text-[11px] text-slate-400">
                          {source.applicationName}
                        </div>
                      </td>
                      <td>{source.source}</td>
                      <td>{formatInteger(source.requests)}</td>
                      <td>{formatPercent(source.share)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </SectionCard>

        <SectionCard
          title="Recent gateway anomaly events"
          description="ML results recorded for gateway targets. Unavailable ML results are not recorded as anomaly events."
          noBodyPadding
        >
          {!telemetry || telemetry.recentAnomalies.length === 0 ? (
            <div className="p-5 sm:p-6">
              <EmptyState
                compact
                icon={<AlertTriangle aria-hidden="true" className="h-5 w-5" />}
                title="No anomaly events observed"
                description="The backend has not recorded an ML anomaly event for gateway traffic."
              />
            </div>
          ) : (
            <div className="table-shell max-h-[24rem] overflow-y-auto">
              <table className="data-table">
                <caption className="sr-only">
                  Recent gateway anomaly events
                </caption>
                <thead className="sticky top-0 z-10">
                  <tr>
                    <th scope="col">Observed</th>
                    <th scope="col">Target</th>
                    <th scope="col">Score</th>
                    <th scope="col">Action</th>
                  </tr>
                </thead>
                <tbody>
                  {telemetry.recentAnomalies.map((event) => (
                    <tr key={event.sequence}>
                      <td>{formatDateTime(event.timestamp)}</td>
                      <td>#{formatInteger(event.targetId)}</td>
                      <td className="font-mono">
                        {formatDecimal(event.anomalyScore)}
                      </td>
                      <td>{titleCase(event.action)}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
          )}
        </SectionCard>
      </div>
    </div>
  );
}
