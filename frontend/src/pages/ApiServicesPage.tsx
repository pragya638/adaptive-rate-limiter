import { useQuery } from "@tanstack/react-query";
import {
  Activity,
  AlertTriangle,
  Gauge,
  Layers,
  ServerCog,
} from "lucide-react";

import { api, apiErrorMessage } from "../api/client";
import { Badge } from "../components/ui/Badge";
import { EmptyState } from "../components/ui/EmptyState";
import { ErrorState } from "../components/ui/ErrorState";
import { LoadingState } from "../components/ui/LoadingState";
import { MetricCard } from "../components/ui/MetricCard";
import { Notice } from "../components/ui/Notice";
import { PageHeader } from "../components/ui/PageHeader";
import { SectionCard } from "../components/ui/SectionCard";
import { useDashboardData } from "../hooks/useDashboardData";
import {
  formatDateTime,
  formatInteger,
  formatRate,
} from "../lib/format";

const POLLING_MS = 5_000;

export function ApiServicesPage() {
  const { systemStatusQuery } = useDashboardData();
  const telemetryQuery = useQuery({
    queryKey: ["gateway-telemetry"],
    queryFn: ({ signal }) => api.gatewayTelemetry(signal),
    refetchInterval: POLLING_MS,
    refetchIntervalInBackground: false,
    refetchOnWindowFocus: true,
    staleTime: POLLING_MS - 1_000,
    retry: 1,
  });

  const telemetry = telemetryQuery.data;
  const systemStatus = systemStatusQuery.data;

  if (telemetryQuery.isPending && !telemetry) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="APIs"
          title="API Services"
          description="Targets and endpoints observed through real gateway traffic, plus active limiter path rules."
        />
        <LoadingState />
      </div>
    );
  }

  if (telemetryQuery.isError && !telemetry) {
    return (
      <div className="space-y-6">
        <PageHeader
          eyebrow="APIs"
          title="API Services"
          description="Targets and endpoints observed through real gateway traffic, plus active limiter path rules."
        />
        <ErrorState
          title="Gateway telemetry unavailable"
          message={apiErrorMessage(telemetryQuery.error)}
          onRetry={() => void telemetryQuery.refetch()}
          isRetrying={telemetryQuery.isFetching}
        />
      </div>
    );
  }

  const targets = telemetry?.targets ?? [];
  const endpoints = telemetry?.endpoints ?? [];
  const rateLimiter = systemStatus?.rateLimiter;

  return (
    <div className="space-y-6">
      <PageHeader
        eyebrow="APIs"
        title="API Services"
        description="Targets and endpoints observed through real gateway traffic, plus active limiter path rules."
        actions={<Badge tone="info">Observed services</Badge>}
      />

      <Notice tone="info" title="Read-only service visibility">
        This view uses public gateway telemetry and does not call management
        endpoints.
      </Notice>

      {telemetry ? (
        <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
          <MetricCard
            label="Observed targets"
            value={formatInteger(targets.length)}
            helper="Targets seen in buffered gateway requests"
            icon={ServerCog}
            tone="brand"
          />
          <MetricCard
            label="Observed endpoints"
            value={formatInteger(endpoints.length)}
            helper="Method and path pairs in telemetry"
            icon={Layers}
            tone="violet"
          />
          <MetricCard
            label="Gateway rate"
            value={formatRate(telemetry.currentRequestsPerSecond)}
            helper="Backend-calculated 10-second window"
            icon={Activity}
            tone="brand"
          />
          <MetricCard
            label="Anomaly events"
            value={formatInteger(telemetry.anomalyEvents)}
            helper="ML results recorded for gateway targets"
            icon={AlertTriangle}
            tone="amber"
          />
        </div>
      ) : null}

      <SectionCard
        title="Observed target services"
        description="Target-level request counts and limiter outcomes from the buffered gateway log."
        noBodyPadding
      >
        {targets.length === 0 ? (
          <div className="p-5 sm:p-6">
            <EmptyState
              icon={<ServerCog aria-hidden="true" className="h-5 w-5" />}
              title="No target services observed"
              description="Targets appear here after real requests are routed through the gateway."
            />
          </div>
        ) : (
          <div className="table-shell max-h-[28rem] overflow-y-auto">
            <table className="data-table">
              <caption className="sr-only">Observed gateway targets</caption>
              <thead className="sticky top-0 z-10">
                <tr>
                  <th scope="col">Target</th>
                  <th scope="col">Requests</th>
                  <th scope="col">Allowed</th>
                  <th scope="col">Rejected</th>
                  <th scope="col">Errors</th>
                </tr>
              </thead>
              <tbody>
                {targets.map((target) => (
                  <tr key={target.targetId}>
                    <td>
                      <div className="font-medium text-slate-800">
                        {target.targetName ?? `Target ${target.targetId}`}
                      </div>
                      <div className="text-[11px] text-slate-400">
                        ID {formatInteger(target.targetId)}
                      </div>
                    </td>
                    <td>{formatInteger(target.requests)}</td>
                    <td className="text-emerald-700">
                      {formatInteger(target.allowed)}
                    </td>
                    <td className="text-rose-700">
                      {formatInteger(target.rejected)}
                    </td>
                    <td>{formatInteger(target.errors)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </SectionCard>

      <SectionCard
        title="Observed endpoints"
        description="Endpoint-level counts from the same buffered gateway request log."
        noBodyPadding
      >
        {endpoints.length === 0 ? (
          <div className="p-5 sm:p-6">
            <EmptyState
              icon={<Layers aria-hidden="true" className="h-5 w-5" />}
              title="No endpoints observed"
              description="Endpoint statistics appear after gateway requests are recorded."
            />
          </div>
        ) : (
          <div className="table-shell max-h-[28rem] overflow-y-auto">
            <table className="data-table">
              <caption className="sr-only">Observed gateway endpoints</caption>
              <thead className="sticky top-0 z-10">
                <tr>
                  <th scope="col">Method</th>
                  <th scope="col">Path</th>
                  <th scope="col">Requests</th>
                  <th scope="col">Rejected</th>
                </tr>
              </thead>
              <tbody>
                {endpoints.map((endpoint) => (
                  <tr
                    key={`${endpoint.method}-${endpoint.path}`}
                  >
                    <td className="font-mono text-xs">{endpoint.method}</td>
                    <td className="font-mono text-xs">{endpoint.path}</td>
                    <td>{formatInteger(endpoint.requests)}</td>
                    <td className="text-rose-700">
                      {formatInteger(endpoint.rejected)}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </SectionCard>

      <SectionCard
        title="Limiter path configuration"
        description="Read-only configuration reported by the system-status endpoint."
      >
        {rateLimiter ? (
          <div className="space-y-4">
            <div className="grid gap-4 sm:grid-cols-3">
              <div>
                <p className="text-xs font-medium text-slate-500">Mode</p>
                <p className="mt-1 font-semibold text-slate-900">
                  {rateLimiter.mode}
                </p>
              </div>
              <div>
                <p className="text-xs font-medium text-slate-500">Window</p>
                <p className="mt-1 font-semibold text-slate-900">
                  {formatInteger(rateLimiter.windowSeconds)}s
                </p>
              </div>
              <div>
                <p className="text-xs font-medium text-slate-500">Store</p>
                <p className="mt-1 font-semibold text-slate-900">
                  {rateLimiter.store}
                </p>
              </div>
            </div>
            <dl className="grid gap-4 text-sm sm:grid-cols-2">
              <div>
                <dt className="text-xs font-medium text-slate-500">
                  Rate-limited paths
                </dt>
                <dd className="mt-1 font-mono text-xs text-slate-700">
                  {rateLimiter.includePaths.join(", ") || "-"}
                </dd>
              </div>
              <div>
                <dt className="text-xs font-medium text-slate-500">
                  Excluded paths
                </dt>
                <dd className="mt-1 font-mono text-xs text-slate-700">
                  {rateLimiter.excludePaths.join(", ") || "-"}
                </dd>
              </div>
            </dl>
            <p className="border-t border-slate-100 pt-3 text-[11px] text-slate-400">
              Snapshot generated {formatDateTime(systemStatus?.timestamp)}
            </p>
          </div>
        ) : (
          <EmptyState
            icon={<Gauge aria-hidden="true" className="h-5 w-5" />}
            title="Limiter configuration unavailable"
            description="The backend did not include rate-limiter configuration in its status snapshot."
          />
        )}
      </SectionCard>

      {telemetry ? (
        <p className="text-[11px] text-slate-400">
          Telemetry generated {formatDateTime(telemetry.generatedAt)}.
        </p>
      ) : null}
    </div>
  );
}
