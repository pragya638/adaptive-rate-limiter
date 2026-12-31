import type { UseQueryResult } from "@tanstack/react-query";
import { ArrowRight, CircleHelp, ShieldAlert } from "lucide-react";

import { apiErrorMessage } from "../../api/client";
import type {
  GatewayAdaptiveDecision,
  GatewayAdaptiveStatus,
} from "../../api/types";
import {
  EMPTY_VALUE,
  formatDateTime,
  formatInteger,
  formatScore,
  ML_SCORE_GUIDE,
  titleCase,
} from "../../lib/format";
import { Badge, type BadgeTone } from "../ui/Badge";
import { EmptyState } from "../ui/EmptyState";
import { ErrorState } from "../ui/ErrorState";
import { LoadingState } from "../ui/LoadingState";
import { SectionCard } from "../ui/SectionCard";

type GatewayAdaptiveQuery = UseQueryResult<GatewayAdaptiveStatus, Error> | undefined;

function trendTone(trend: string): BadgeTone {
  if (trend === "ANOMALY") return "danger";
  if (trend === "RISING") return "warning";
  if (trend === "FALLING") return "success";
  return "neutral";
}

function QueryFallback({
  query,
  title,
}: {
  query: GatewayAdaptiveQuery;
  title: string;
}) {
  if (query?.isError) {
    return (
      <ErrorState
        title={title}
        message={apiErrorMessage(query.error)}
        onRetry={() => void query.refetch()}
        isRetrying={query.isFetching}
      />
    );
  }
  if (!query?.data) {
    return <LoadingState />;
  }
  return (
    <EmptyState
      compact
      icon={<CircleHelp aria-hidden="true" className="h-5 w-5" />}
      title="No gateway targets reported"
      description="/api/gateway/adaptive did not include any target statuses. No limits are estimated here."
    />
  );
}

function DecisionTransition({ decision }: { decision: GatewayAdaptiveDecision }) {
  return (
    <div className="flex items-center gap-3 rounded-xl bg-slate-50 px-4 py-3 ring-1 ring-slate-200">
      <div className="text-center">
        <p className="text-[10px] font-semibold uppercase tracking-wide text-slate-400">
          Previous
        </p>
        <p className="mt-0.5 text-lg font-bold text-slate-700">
          {formatInteger(decision.previousLimit)}
        </p>
      </div>
      <ArrowRight aria-hidden="true" className="h-4 w-4 shrink-0 text-slate-400" />
      <div className="text-center">
        <p className="text-[10px] font-semibold uppercase tracking-wide text-slate-400">
          New
        </p>
        <p className="mt-0.5 text-lg font-bold text-slate-950">
          {formatInteger(decision.newLimit)}
        </p>
      </div>
      <div className="ml-auto text-right">
        <p className="text-[10px] font-semibold uppercase tracking-wide text-slate-400">
          Decided at
        </p>
        <p className="mt-0.5 text-xs font-medium text-slate-600">
          {formatDateTime(decision.timestamp)}
        </p>
      </div>
    </div>
  );
}

export function GatewayAdaptiveSummaryCard({
  query,
}: {
  query: GatewayAdaptiveQuery;
}) {
  const status = query?.data;
  const target = status?.targets[0];
  const decision = status?.recentDecisions[0];

  return (
    <SectionCard
      title="Gateway adaptive status"
      description="Effective limit and latest controller decision for gateway targets. Reported by /api/gateway/adaptive, separate from the global limiter."
      actions={
        status ? (
          <Badge tone={status.enabled ? "success" : "warning"} dot>
            {status.enabled ? "Enabled" : "Disabled"} · {titleCase(status.mode)}
          </Badge>
        ) : null
      }
    >
      {!status || !target ? (
        <QueryFallback query={query} title="Gateway adaptive status unavailable" />
      ) : (
        <>
          <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
            <div className="rounded-xl border border-brand-200 bg-brand-50/60 p-4">
              <p className="text-xs font-medium text-slate-600">
                Gateway effective limit · Target #{formatInteger(target.targetId)}
              </p>
              <p className="mt-1 text-2xl font-bold text-slate-950">
                {formatInteger(target.currentLimit)}
                <span className="ml-1 text-xs font-medium text-slate-500">
                  / window
                </span>
              </p>
              <p className="mt-0.5 text-[11px] text-slate-500">
                Live value from target status
              </p>
            </div>
            <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
              <p className="text-xs font-medium text-slate-500">
                Initial / static limit
              </p>
              <p className="mt-1 text-xl font-semibold text-slate-900">
                {formatInteger(status.initialLimit)}
              </p>
              <p className="mt-0.5 text-[11px] text-slate-400">
                Configured initial gateway limit
              </p>
            </div>
            <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
              <p className="text-xs font-medium text-slate-500">
                Configured target limit
              </p>
              <p className="mt-1 text-xl font-semibold text-slate-900">
                {formatInteger(target.configuredLimit)}
              </p>
              <p className="mt-0.5 text-[11px] text-slate-400">
                Target #{formatInteger(target.targetId)} baseline
              </p>
            </div>
            <div className="rounded-xl border border-slate-200 bg-slate-50/70 p-4">
              <p className="text-xs font-medium text-slate-500">
                Adaptive bounds
              </p>
              <p className="mt-1 text-xl font-semibold text-slate-900">
                {formatInteger(status.minLimit)}–{formatInteger(status.maxLimit)}
              </p>
              <p className="mt-0.5 text-[11px] text-slate-400">
                Observation every {formatInteger(status.observationIntervalSeconds)}s
              </p>
            </div>
          </div>

          <div className="mt-4 border-t border-slate-100 pt-4">
            <div className="flex items-center justify-between gap-3">
              <h3 className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                Latest gateway adaptive decision
              </h3>
              {decision ? (
                <Badge tone={trendTone(decision.trend)} dot>
                  {titleCase(decision.trend)}
                </Badge>
              ) : null}
            </div>

            {decision ? (
              <div className="mt-3">
                <DecisionTransition decision={decision} />
                <p className="mt-3 text-xs leading-5 text-slate-600">
                  {decision.reason}
                </p>
              </div>
            ) : target.lastDecision ? (
              <p className="mt-3 text-sm text-slate-700">
                Last controller output: {titleCase(target.lastDecision)}. Previous
                and new limits are not available in recent decisions.
              </p>
            ) : (
              <div className="mt-3">
                <EmptyState
                  compact
                  title="No gateway decision yet"
                  description="The backend has not reported a gateway adaptive decision. No decision is inferred."
                />
              </div>
            )}

            <dl className="mt-4 grid gap-4 text-xs sm:grid-cols-2 xl:grid-cols-4">
              <div>
                <dt className="font-medium text-slate-500">
                  Latest target ML score
                </dt>
                <dd className="mt-0.5 font-mono font-semibold text-slate-900">
                  {formatScore(target.anomalyScore)}
                </dd>
              </div>
              <div>
                <dt className="font-medium text-slate-500">Last anomaly at</dt>
                <dd className="mt-0.5 text-slate-700">
                  {formatDateTime(target.lastAnomalyAt)}
                </dd>
              </div>
              <div>
                <dt className="font-medium text-slate-500">Last evaluated</dt>
                <dd className="mt-0.5 text-slate-700">
                  {formatDateTime(target.lastEvaluatedAt)}
                </dd>
              </div>
              <div>
                <dt className="font-medium text-slate-500">Last limit change</dt>
                <dd className="mt-0.5 text-slate-700">
                  {formatDateTime(target.lastChangedAt)}
                </dd>
              </div>
            </dl>
            <p className="mt-3 text-[11px] font-medium text-slate-600">{ML_SCORE_GUIDE}</p>
            <p className="mt-2 border-t border-slate-100 pt-3 text-[11px] leading-5 text-slate-400">
               The ML score is the latest gateway ML check and is not a
               calibrated probability. A score alone does not prove a limit change;
               only backend-reported decisions establish that relationship.
            </p>
          </div>
        </>
      )}
    </SectionCard>
  );
}

export function GatewayAnomalyCard({
  query,
}: {
  query: GatewayAdaptiveQuery;
}) {
  const status = query?.data;
  const target = status?.targets[0];
  const anomalyDecision = status?.recentDecisions.find(
    (entry) => entry.trend === "ANOMALY",
  );
  const latestLimitChange = status?.recentDecisions.find(
    (entry) => entry.previousLimit !== entry.newLimit,
  );
  const mlSawAnomaly = Boolean(target?.anomaly || anomalyDecision);

  if (!status || !target) {
    return (
      <SectionCard
        title="Gateway target ML check"
        description="ML check reported for gateway targets by /api/gateway/adaptive."
      >
        <QueryFallback
          query={query}
          title="Gateway ML check unavailable"
        />
      </SectionCard>
    );
  }

  return (
    <SectionCard
      title="Gateway target ML check"
      description={`ML check for gateway target #${formatInteger(target.targetId)}, evaluated ${formatDateTime(target.lastEvaluatedAt)}. Separate from the global limiter; the last ML score stays visible when traffic is idle.`}
      actions={
        <Badge tone={target.anomaly ? "danger" : "success"} dot>
          {target.anomaly ? "Anomaly" : titleCase(target.anomalyPrediction) || "Normal"}
        </Badge>
      }
    >
      <dl className="grid gap-4 text-sm sm:grid-cols-2 xl:grid-cols-4">
        <div>
          <dt className="text-xs font-medium text-slate-500">Target</dt>
          <dd className="mt-0.5 font-semibold text-slate-900">
            #{formatInteger(target.targetId)}
          </dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-slate-500">Prediction</dt>
          <dd className="mt-0.5 font-semibold text-slate-900">
            {target.anomalyPrediction
              ? titleCase(target.anomalyPrediction)
              : EMPTY_VALUE}
          </dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-slate-500">Anomaly score</dt>
          <dd className="mt-0.5 font-mono font-semibold text-slate-900">
            {formatScore(target.anomalyScore)}
          </dd>
        </div>
        <div>
          <dt className="text-xs font-medium text-slate-500">Last anomaly at</dt>
          <dd className="mt-0.5 text-slate-700">
            {formatDateTime(target.lastAnomalyAt)}
          </dd>
        </div>
      </dl>

      <div className="mt-4 border-t border-slate-100 pt-4">
        <div className="flex items-center justify-between gap-3">
          <h3 className="text-xs font-semibold uppercase tracking-wide text-slate-500">
            Associated adaptive decision
          </h3>
          {anomalyDecision ? (
            <Badge tone={trendTone(anomalyDecision.trend)} dot>
              {titleCase(anomalyDecision.trend)}
            </Badge>
          ) : null}
        </div>
        {anomalyDecision || latestLimitChange || mlSawAnomaly ? (
          <div className="mt-3 space-y-3">
            {anomalyDecision ? (
              <div>
                <DecisionTransition decision={anomalyDecision} />
                <p className="mt-2 text-xs leading-5 text-slate-600">
                  {anomalyDecision.reason} · {formatDateTime(anomalyDecision.timestamp)}
                </p>
              </div>
            ) : null}
            {latestLimitChange && latestLimitChange !== anomalyDecision ? (
              <div className="rounded-lg bg-slate-50 p-3 text-xs leading-5 text-slate-700 ring-1 ring-slate-200">
                <p className="font-semibold text-slate-900">
                  Limit {formatInteger(latestLimitChange.previousLimit)} →{" "}
                  {formatInteger(latestLimitChange.newLimit)} at{" "}
                  {formatDateTime(latestLimitChange.timestamp)}
                </p>
                <p className="mt-1">
                  {latestLimitChange.reason}
                  {mlSawAnomaly
                    ? ` The ML check also flagged unusual traffic (score ${formatScore(target.anomalyScore)})${target.lastAnomalyAt ? ` at ${formatDateTime(target.lastAnomalyAt)}` : ""}, but this limit change came from the traffic-spike rule, not the ML rule.`
                    : ""}
                </p>
              </div>
            ) : null}
            {!anomalyDecision && !latestLimitChange && mlSawAnomaly ? (
              <p className="text-xs leading-5 text-slate-600">
                The ML check flagged unusual traffic (score{" "}
                {formatScore(target.anomalyScore)}
                {target.lastAnomalyAt
                  ? ` at ${formatDateTime(target.lastAnomalyAt)}`
                  : ""}
                ), but the limit did not change.
              </p>
            ) : null}
          </div>
        ) : (
          <div className="mt-3">
            <EmptyState
              compact
              icon={<ShieldAlert aria-hidden="true" className="h-5 w-5" />}
              title="No limit change or ML anomaly yet"
              description="Nothing unusual has been flagged and no gateway limit has changed for this target yet."
            />
          </div>
        )}
        <p className="mt-3 text-[11px] leading-5 text-slate-400">
          Per-target ML check (may differ from the global limiter). A limit change
          is shown here only when the backend reports one.
        </p>
      </div>

      <div className="mt-4 border-t border-slate-100 pt-4">
        <h3 className="text-xs font-semibold uppercase tracking-wide text-slate-500">
          Recovery information
        </h3>
        <dl className="mt-3 grid gap-4 text-xs sm:grid-cols-2 xl:grid-cols-4">
          <div>
            <dt className="font-medium text-slate-500">Current effective limit</dt>
            <dd className="mt-0.5 font-mono font-semibold text-slate-900">
              {formatInteger(target.currentLimit)} / window
            </dd>
          </div>
          <div>
            <dt className="font-medium text-slate-500">Configured target limit</dt>
            <dd className="mt-0.5 font-mono font-semibold text-slate-900">
              {formatInteger(target.configuredLimit)} / window
            </dd>
          </div>
          <div>
            <dt className="font-medium text-slate-500">
              Consecutive calm windows
            </dt>
            <dd className="mt-0.5 font-mono font-semibold text-slate-900">
              {formatInteger(target.consecutiveNormalWindows)}
              <span className="ml-1 font-sans text-[11px] font-normal text-slate-500">(recovery-growth counter)</span>
            </dd>
          </div>
          <div>
            <dt className="font-medium text-slate-500">Last limit change</dt>
            <dd className="mt-0.5 text-slate-700">
              {formatDateTime(target.lastChangedAt)}
            </dd>
          </div>
        </dl>
        <p className="mt-3 text-[11px] leading-5 text-slate-400">
          Backend-reported target state. The consecutive calm counter tracks
          sustained low-error windows with meaningful traffic used for gradual
          limit growth; it resets to 0 on idle or spiky windows, so 0 does not
           imply an ML "Normal" check is missing. Calm/recovery decisions
          are listed in the recent gateway decisions table below.
        </p>
      </div>
    </SectionCard>
  );
}

export function GatewayDecisionsCard({
  query,
}: {
  query: GatewayAdaptiveQuery;
}) {
  const decisions = query?.data?.recentDecisions ?? [];

  return (
    <SectionCard
      title="Recent gateway adaptive decisions"
      description="Backend-reported gateway limit changes, newest first. Includes anomaly-linked, rising-traffic, and calm/recovery decisions."
      noBodyPadding
    >
      {decisions.length === 0 ? (
        <div className="p-5 sm:p-6">
          <EmptyState
            compact
            title="No gateway decisions reported"
            description="/api/gateway/adaptive has no recent decision history for gateway targets."
          />
        </div>
      ) : (
        <div className="table-shell max-h-[32rem] overflow-y-auto">
          <table className="data-table">
            <caption className="sr-only">
              Recent gateway adaptive decisions
            </caption>
            <thead className="sticky top-0 z-10">
              <tr>
                <th scope="col">Observed</th>
                <th scope="col">Target</th>
                <th scope="col">Previous</th>
                <th scope="col">New</th>
                <th scope="col">Trend</th>
                <th scope="col">Reason</th>
              </tr>
            </thead>
            <tbody>
              {decisions.map((decision, index) => (
                <tr key={`${decision.targetId}-${decision.timestamp}-${index}`}>
                  <td>{formatDateTime(decision.timestamp)}</td>
                  <td>#{formatInteger(decision.targetId)}</td>
                  <td className="font-mono">
                    {formatInteger(decision.previousLimit)}
                  </td>
                  <td className="font-mono font-semibold text-slate-900">
                    {formatInteger(decision.newLimit)}
                  </td>
                  <td>
                    <Badge tone={trendTone(decision.trend)} dot>
                      {titleCase(decision.trend)}
                    </Badge>
                  </td>
                  <td className="text-xs leading-5 text-slate-600">
                    {decision.reason}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </SectionCard>
  );
}
