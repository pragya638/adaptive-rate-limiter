import { Activity, CircleHelp, ShieldCheck, ShieldX } from "lucide-react";

import type { AdaptiveStatus } from "../../api/types";
import {
  EMPTY_VALUE,
  formatDateTime,
  formatScore,
  ML_SCORE_GUIDE,
  titleCase,
} from "../../lib/format";
import { Badge } from "../ui/Badge";
import { EmptyState } from "../ui/EmptyState";
import { SectionCard } from "../ui/SectionCard";

export function AnomalySummaryCard({
  status,
}: {
  status: AdaptiveStatus | undefined;
}) {
  const anomaly = status?.latestAnomaly;

  if (!status?.enabled) {
    return (
      <SectionCard
        title="Latest ML check (global limiter)"
        description="Global limiter ML check from the latest evaluation. Separate from gateway target status below."
      >
        <EmptyState
          compact
          icon={<CircleHelp aria-hidden="true" className="h-5 w-5" />}
          title="Adaptive mode is inactive"
          description="The backend is running in static mode, so ML checks are not run."
        />
      </SectionCard>
    );
  }

  if (!anomaly) {
    return (
      <SectionCard
        title="Latest ML check (global limiter)"
        description="Global limiter ML check from the latest evaluation. Separate from gateway target status below."
      >
        <EmptyState
          compact
          icon={<Activity aria-hidden="true" className="h-5 w-5" />}
          title="No ML check yet"
          description="Adaptive mode is enabled, but the backend has not finished an evaluation window yet."
        />
      </SectionCard>
    );
  }

  if (!anomaly.available) {
    return (
      <SectionCard
        title="Latest ML check (global limiter)"
        description="Global limiter ML check from the latest evaluation. Separate from gateway target status below."
        actions={<Badge tone="warning" dot>ML unavailable</Badge>}
      >
        <EmptyState
          compact
          icon={<CircleHelp aria-hidden="true" className="h-5 w-5" />}
          title="ML check unavailable"
          description="The ML check did not return a result for the latest evaluation. The backend used its fallback rule."
        />
      </SectionCard>
    );
  }

  const isAnomaly = anomaly.isAnomaly === true;

  return (
    <SectionCard
      title="Latest ML check (global limiter)"
      description="Global limiter ML check from the latest evaluation. Separate from per-target gateway ML checks below."
      actions={
        <Badge tone={isAnomaly ? "danger" : "success"} dot>
          {isAnomaly ? "Anomaly" : "Normal"}
        </Badge>
      }
    >
      <div className="flex items-start gap-4">
        <span
          className={`flex h-12 w-12 shrink-0 items-center justify-center rounded-2xl ring-1 ${
            isAnomaly
              ? "bg-rose-50 text-rose-600 ring-rose-100"
              : "bg-emerald-50 text-emerald-600 ring-emerald-100"
          }`}
        >
          {isAnomaly ? (
            <ShieldX aria-hidden="true" className="h-6 w-6" />
          ) : (
            <ShieldCheck aria-hidden="true" className="h-6 w-6" />
          )}
        </span>
        <dl className="grid min-w-0 flex-1 grid-cols-2 gap-x-4 gap-y-3 text-sm">
          <div>
            <dt className="text-xs font-medium text-slate-500">Prediction</dt>
            <dd className="mt-0.5 font-semibold text-slate-900">
              {titleCase(anomaly.prediction)}
            </dd>
          </div>
          <div>
            <dt className="text-xs font-medium text-slate-500">Anomaly score</dt>
            <dd className="mt-0.5 font-mono font-semibold text-slate-900">
              {formatScore(anomaly.anomalyScore)}
            </dd>
          </div>
          <div>
            <dt className="text-xs font-medium text-slate-500">Model</dt>
            <dd className="mt-0.5 font-semibold text-slate-900">
              {anomaly.model ?? EMPTY_VALUE}
            </dd>
          </div>
          <div>
            <dt className="text-xs font-medium text-slate-500">
              Evaluated at
            </dt>
            <dd className="mt-0.5 text-slate-700">
              {formatDateTime(status.lastEvaluationAt)}
            </dd>
          </div>
        </dl>
      </div>
      <p className="mt-3 text-[11px] font-medium text-slate-600">{ML_SCORE_GUIDE}</p>
      <p className="mt-2 border-t border-slate-100 pt-3 text-[11px] leading-5 text-slate-400">
        Isolation Forest score (technical detail): not a calibrated probability.
        Higher values mean more unusual traffic.
      </p>
    </SectionCard>
  );
}
