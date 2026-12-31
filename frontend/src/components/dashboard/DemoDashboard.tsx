import { useEffect, useState } from "react";
import {
  CartesianGrid,
  Legend,
  Line,
  LineChart,
  ResponsiveContainer,
  Tooltip,
  XAxis,
  YAxis,
} from "recharts";
import { Activity, CircleGauge, Play, Square, ShieldAlert } from "lucide-react";

import type {
  DemoSceneStatus,
  GatewayAdaptiveStatus,
  GatewayDecisionLogEntry,
  GatewayAdaptiveTargetStatus,
} from "../../api/types";
import { ChartEmpty } from "../charts/ChartEmpty";
import { axisProps, chartColors, legendStyle, tooltipStyle } from "../charts/chartTheme";
import { Badge, type BadgeTone } from "../ui/Badge";
import { SectionCard } from "../ui/SectionCard";
import {
  EMPTY_VALUE,
  formatDateTime,
  formatDecimal,
  formatInteger,
  formatPercent,
  formatRate,
  formatScore,
  formatShortTime,
  ML_SCORE_GUIDE,
  titleCase,
} from "../../lib/format";

const CLEAN_TARGET_NAMES = new Set(["Orders API", "Payments API"]);
const DEMO_CLIENTS = ["mobile-app", "suspicious-client"] as const;

const SCENES = [
  {
    id: "NORMAL",
    label: "Normal traffic",
    expected: "Limit should stay or rise; ML: normal",
  },
  {
    id: "LEGIT_BURST",
    label: "Legit burst (low error)",
    expected: "Limit should stay or rise; ML: normal",
  },
  {
    id: "FLOOD",
    label: "Flood attack",
    expected: "suspicious-client hits 429s, mobile-app stays 200; ML: anomaly, limit decreases",
  },
  {
    id: "IDLE",
    label: "Idle / recovery",
    expected: "Traffic stops; limit moves toward 60",
  },
] as const;

function displayTargetName(name: string | null | undefined, targetId: number): string {
  if (name && CLEAN_TARGET_NAMES.has(name)) {
    return name;
  }
  return `Target ${targetId}`;
}

function countTotals(counts: DemoSceneStatus["counts"] | undefined) {
  let allowed = 0;
  let blocked = 0;
  let other = 0;
  for (const clientId of DEMO_CLIENTS) {
    allowed += counts?.[clientId]?.status200 ?? 0;
    blocked += counts?.[clientId]?.status429 ?? 0;
    other += counts?.[clientId]?.other ?? 0;
  }
  return { allowed, blocked, other, total: allowed + blocked + other };
}

function decisionTone(decision: string | null | undefined): BadgeTone {
  if (decision === "DECREASE_LIMIT" || decision === "ANOMALY") return "danger";
  if (decision === "INCREASE_LIMIT") return "success";
  if (decision === "KEEP_LIMIT") return "info";
  return "neutral";
}

function buildChartPoints(decisions: GatewayDecisionLogEntry[], target: GatewayAdaptiveTargetStatus | undefined) {
  const chronological = [...decisions].reverse().map((entry) => ({
    time: entry.timestamp,
    limit: entry.newLimit,
    currentRps: entry.currentRps,
    ewmaRps: entry.ewmaRps,
  }));
  if (target?.lastEvaluatedAt) {
    const last = chronological[chronological.length - 1];
    if (!last || last.time !== target.lastEvaluatedAt) {
      chronological.push({
        time: target.lastEvaluatedAt,
        limit: target.currentLimit,
        currentRps: target.currentRequestRatePerSecond,
        ewmaRps: target.ewmaRequestRatePerSecond,
      });
    }
  }
  return chronological;
}

function LiveMiniChart({
  title,
  data,
  series,
  yLabel,
}: {
  title: string;
  data: Array<{ time: string; limit: number; currentRps: number; ewmaRps: number }>;
  series: Array<{ key: "limit" | "currentRps" | "ewmaRps"; name: string; color: string }>;
  yLabel: string;
}) {
  return (
    <div className="rounded-xl border border-slate-200 bg-white p-4">
      <div className="flex items-center justify-between">
        <h3 className="text-xs font-semibold uppercase tracking-wide text-slate-500">{title}</h3>
        <span className="text-[11px] text-slate-400">live</span>
      </div>
      {data.length === 0 ? (
        <ChartEmpty
          title="Waiting for the first observation"
          description="The chart appears after the backend completes a real gateway window."
        />
      ) : (
        <div className="mt-2 h-[180px] w-full">
          <ResponsiveContainer width="100%" height="100%">
            <LineChart data={data} margin={{ top: 8, right: 8, left: -12, bottom: 0 }}>
              <CartesianGrid strokeDasharray="3 3" stroke={chartColors.grid} vertical={false} />
              <XAxis
                dataKey="time"
                tickFormatter={(value) => formatShortTime(String(value))}
                minTickGap={34}
                {...axisProps}
              />
              <YAxis tickFormatter={(value) => formatDecimal(Number(value))} width={48} {...axisProps} />
              <Tooltip
                contentStyle={tooltipStyle}
                labelFormatter={(value) => formatDateTime(String(value))}
                formatter={(value, name) => [`${formatDecimal(Number(value))} ${yLabel}`, String(name)]}
              />
              <Legend wrapperStyle={legendStyle} iconType="circle" />
              {series.map((line) => (
                <Line
                  key={line.key}
                  type="monotone"
                  dataKey={line.key}
                  name={line.name}
                  stroke={line.color}
                  strokeWidth={2.2}
                  dot={data.length === 1}
                  activeDot={{ r: 4 }}
                  isAnimationActive={false}
                />
              ))}
            </LineChart>
          </ResponsiveContainer>
        </div>
      )}
    </div>
  );
}

export function DemoDashboard({
  status,
  initialLimit,
  decisionLog,
  scene,
  sceneError,
  onStartScene,
  onStopScene,
}: {
  status: GatewayAdaptiveStatus | undefined;
  initialLimit: number;
  decisionLog: GatewayDecisionLogEntry[];
  scene: DemoSceneStatus | undefined;
  sceneError: string | null;
  onStartScene: (sceneId: string, targetId: number) => void;
  onStopScene: () => void;
}) {
  const targets = status?.targets ?? [];
  const registeredTargets = scene?.targets ?? [];
  const [selectedTargetId, setSelectedTargetId] = useState<number | null>(null);
  const effectiveTargetId = selectedTargetId
    ?? registeredTargets.find((t) => t.name === "Orders API")?.id
    ?? registeredTargets[0]?.id
    ?? null;
  const target = targets.find((t) => t.targetId === effectiveTargetId);
  const targetDecisions = decisionLog.filter((entry) => entry.targetId === effectiveTargetId);
  const latestDecision = [...targetDecisions].sort((a, b) => b.timestamp.localeCompare(a.timestamp))[0] ?? null;
  const windowUpdatedAt = formatShortTime(latestDecision?.timestamp ?? target?.lastEvaluatedAt);
  const latestDrop = [...targetDecisions]
    .sort((a, b) => a.timestamp.localeCompare(b.timestamp))
    .filter((entry) => entry.previousLimit > entry.newLimit)
    .at(-1) ?? null;
  const dropContext = `${latestDrop?.reason ?? ""} ${latestDrop?.decision ?? ""} ${latestDrop?.prediction ?? ""}`;
  const dropReason = /flood|spike/i.test(dropContext)
    ? "Flood"
    : /anomaly/i.test(dropContext)
      ? "ML anomaly"
      : /burst/i.test(dropContext)
        ? "Traffic burst"
        : titleCase((latestDrop?.reason ?? "high traffic").replace(/[^a-z0-9 ]/gi, " ").trim().split(/\s+/).slice(0, 3).join(" "));
  const dropTime = latestDrop
    ? new Date(latestDrop.timestamp).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })
    : "";
  const limitDropLine =
    target && target.currentLimit < initialLimit && latestDrop
      ? `Limit ${formatInteger(target.currentLimit)} because ${dropReason} at ${dropTime}. Recovering toward ${formatInteger(initialLimit)} while traffic is calm.`
      : target && target.currentLimit < initialLimit
        ? `Limit ${formatInteger(target.currentLimit)} is below base ${formatInteger(initialLimit)}; recovering while traffic is calm.`
        : null;
  const chartPoints = buildChartPoints(targetDecisions, target);
  const running = Boolean(scene?.running);
  const anomaly = Boolean(target?.anomaly);
  const prediction = target?.anomalyPrediction;
  const lastMlAt = target?.lastAnomalyAt ?? target?.lastEvaluatedAt ?? null;
  const mlStale = Boolean(
    target &&
      target.currentRequestRatePerSecond === 0 &&
      target.lastWindowRequests === 0 &&
      (!lastMlAt || Date.now() - new Date(lastMlAt).getTime() > (status?.observationIntervalSeconds ?? 30) * 2000),
  );

  const [lastSceneTotalsByTarget, setLastSceneTotalsByTarget] = useState<
    Record<number, DemoSceneStatus>
  >({});
  useEffect(() => {
    if (scene?.scene && scene.targetId) {
      setLastSceneTotalsByTarget((current) => ({
        ...current,
        [scene.targetId]: scene,
      }));
    }
  }, [scene]);

  const selectedLastScene =
    effectiveTargetId !== null ? lastSceneTotalsByTarget[effectiveTargetId] ?? null : null;
  const activeSceneForSelected =
    scene?.scene && scene.targetId === effectiveTargetId ? scene : null;
  const totalsScene = running && activeSceneForSelected ? activeSceneForSelected : selectedLastScene;
  const totals = countTotals(totalsScene?.counts);
  const sceneForLine = totalsScene;
  const sceneDecisions = sceneForLine?.scene
    ? decisionLog.filter(
        (entry) =>
          entry.targetId === sceneForLine.targetId &&
          (!sceneForLine.startedAt || entry.timestamp >= sceneForLine.startedAt) &&
          (!sceneForLine.finishedAt || entry.timestamp <= sceneForLine.finishedAt),
      )
    : [];
  const sceneLimitChange = sceneDecisions.find(
    (entry) => entry.previousLimit !== entry.newLimit,
  );
  const firstSceneLimit = sceneLimitChange?.previousLimit ?? null;
  const lastSceneLimit = sceneLimitChange?.newLimit ?? null;
  const limitPart =
    firstSceneLimit !== null && lastSceneLimit !== null && firstSceneLimit !== lastSceneLimit
      ? ` Limit ${firstSceneLimit} -> ${lastSceneLimit}.`
      : lastSceneLimit !== null
        ? ` Limit stayed at ${lastSceneLimit}.`
        : "";
  const selectedTargetLabel = displayTargetName(
    registeredTargets.find((t) => t.id === effectiveTargetId)?.name ?? target?.targetName,
    effectiveTargetId ?? 0,
  );
  const lastSceneLine = !sceneForLine?.scene
    ? `No scene run on ${selectedTargetLabel} yet. Pick a target and click Run to see real gateway traffic.`
    : `Last scene: ${titleCase(sceneForLine.scene)} on ${displayTargetName(
        sceneForLine.targetName ?? registeredTargets.find((t) => t.id === sceneForLine.targetId)?.name,
        sceneForLine.targetId,
      )}. ${totals.total} requests, ${totals.allowed} allowed, ${totals.blocked} blocked${
        totals.other > 0 ? `, ${totals.other} other` : ""
      }.${limitPart}`;

  return (
    <div className="space-y-5">
      <div className="flex flex-col gap-3 rounded-2xl border border-slate-200 bg-white px-5 py-4 shadow-sm sm:flex-row sm:items-center sm:justify-between">
        <div>
          <p className="text-xs font-semibold uppercase tracking-wide text-brand-600">
            Guided live demo
          </p>
          <p className="mt-0.5 text-sm text-slate-600">
            Pick a target, run a scene, and watch real gateway traffic change the limit.
          </p>
          <p className="mt-1.5 text-sm font-medium text-slate-900" data-testid="last-scene-summary">
            {lastSceneLine}
          </p>
        </div>
        <div className="flex flex-wrap items-center gap-2" role="group" aria-label="Target selector">
          {registeredTargets.length === 0 ? (
            <span className="text-xs text-slate-400">No registered targets</span>
          ) : (
            registeredTargets.map((candidate) => {
              const active = candidate.id === effectiveTargetId;
              return (
                <button
                  key={candidate.id}
                  type="button"
                  onClick={() => setSelectedTargetId(candidate.id)}
                  aria-pressed={active}
                  className={`rounded-full px-4 py-1.5 text-xs font-semibold transition ${
                    active
                      ? "bg-brand-600 text-white shadow-sm"
                      : "border border-slate-200 bg-slate-50 text-slate-600 hover:bg-slate-100"
                  }`}
                >
                  {displayTargetName(candidate.name, candidate.id)}
                </button>
              );
            })
          )}
        </div>
      </div>

      {target ? (
        <div className="grid gap-4 sm:grid-cols-2 xl:grid-cols-4">
          <div className="rounded-2xl border border-brand-200 bg-gradient-to-br from-brand-50 to-white p-5 shadow-sm">
            <div className="flex items-center justify-between">
              <p className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                Current limit
              </p>
              <CircleGauge aria-hidden="true" className="h-4 w-4 text-brand-600" />
            </div>
            <p className="mt-2 text-5xl font-bold tracking-tight text-slate-950" data-testid="current-limit">
              {formatInteger(target.currentLimit)}
            </p>
            <p className="mt-2 text-xs font-medium text-slate-500">
              Base limit <span className="font-mono font-semibold text-slate-700">{formatInteger(initialLimit)}</span> · per client · target window 60s
            </p>
            {limitDropLine ? (
              <p className="mt-2 rounded-lg bg-amber-50 px-2.5 py-1.5 text-[11px] font-medium leading-4 text-amber-900" data-testid="limit-drop-reason">
                {limitDropLine}
              </p>
            ) : null}
          </div>

          <div className={`rounded-2xl border p-5 shadow-sm ${mlStale ? "border-slate-200 bg-slate-50/70" : anomaly ? "border-rose-200 bg-rose-50/70" : "border-emerald-200 bg-emerald-50/70"}`}>
            <div className="flex items-center justify-between">
              <p className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                ML detection
              </p>
              <ShieldAlert aria-hidden="true" className={`h-4 w-4 ${mlStale ? "text-slate-400" : anomaly ? "text-rose-600" : "text-emerald-600"}`} />
            </div>
            <div className="mt-2 flex items-baseline gap-2">
              <p className="text-4xl font-bold tracking-tight text-slate-950" data-testid="ml-score">
                {formatScore(target.anomalyScore)}
              </p>
              <Badge tone={mlStale ? "neutral" : anomaly ? "danger" : "success"} dot={!mlStale}>
                {mlStale ? "Awaiting traffic" : anomaly ? "Anomaly" : prediction ? titleCase(prediction) : "Normal"}
              </Badge>
            </div>
            <p className="mt-2 text-xs text-slate-500">
                {mlStale
                  ? `Last ML score (traffic is idle now) · evaluated ${formatDateTime(lastMlAt)}. A new score appears when traffic returns.`
                  : `Last ML score · evaluated ${formatDateTime(lastMlAt)}`}
            </p>
            <p className="mt-1 text-[11px] font-medium text-slate-600">{ML_SCORE_GUIDE}</p>
          </div>

          <div className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
            <div className="flex items-center justify-between">
              <p className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                Request rate
              </p>
              <Activity aria-hidden="true" className="h-4 w-4 text-violet-600" />
            </div>
            <dl className="mt-3 space-y-2 text-sm">
              <div className="flex items-baseline justify-between">
                <dt className="text-slate-500">Current RPS</dt>
                <dd className="font-mono text-lg font-semibold text-slate-900" data-testid="current-rps">
                  {formatRate(target.currentRequestRatePerSecond)}
                </dd>
              </div>
              <div className="flex items-baseline justify-between">
                <dt className="text-slate-500">EWMA RPS</dt>
                <dd className="font-mono text-lg font-semibold text-brand-700" data-testid="ewma-rps">
                  {formatRate(target.ewmaRequestRatePerSecond)}
                </dd>
              </div>
            </dl>
          </div>

          <div className="rounded-2xl border border-slate-200 bg-white p-5 shadow-sm">
            <p className="text-xs font-semibold uppercase tracking-wide text-slate-500">
              Window rates
            </p>
            <dl className="mt-3 space-y-2 text-sm">
              <div className="flex items-baseline justify-between">
                <dt className="text-slate-500">Error rate</dt>
                <dd className={`font-mono text-lg font-semibold ${(latestDecision?.errorRate ?? target.windowErrorRate) === 0 ? "text-emerald-700" : "text-slate-900"}`} data-testid="error-rate">
                  {formatPercent(latestDecision?.errorRate ?? target.windowErrorRate)}
                </dd>
              </div>
              <div className="flex items-baseline justify-between">
                <dt className="text-slate-500">Rejection rate</dt>
                <dd className="font-mono text-lg font-semibold text-rose-600" data-testid="rejection-rate">
                  {formatPercent(latestDecision?.rejectionRate ?? target.windowRejectionRate ?? 0)}
                </dd>
              </div>
            </dl>
            <p className="mt-2 text-[11px] leading-4 text-slate-500" data-testid="window-rates-help">
              Error = target API failed. Rejection = gateway blocked with 429. Last completed 30s window, updated {windowUpdatedAt}.
            </p>
            <p className="mt-1 text-[11px] text-slate-400">
              Evaluation window: {formatInteger(status?.observationIntervalSeconds ?? 30)}s (target limit window: 60s)
            </p>
          </div>
        </div>
      ) : (
        <SectionCard title="Waiting for gateway traffic">
          <p className="text-sm text-slate-600">
            The selected target appears as soon as the backend observes real requests.
          </p>
        </SectionCard>
      )}

      <div className="grid gap-4 xl:grid-cols-2">
        <LiveMiniChart
          title="Limit over time"
          data={chartPoints}
          yLabel="req/window"
          series={[{ key: "limit", name: "Current limit", color: chartColors.brand }]}
        />
        <LiveMiniChart
          title="RPS over time"
          data={chartPoints}
          yLabel="req/s"
          series={[
            { key: "currentRps", name: "Current RPS", color: chartColors.violet },
            { key: "ewmaRps", name: "EWMA RPS", color: chartColors.accent },
          ]}
        />
      </div>

      <SectionCard
        title="Demo scenes"
        description="Every button sends real requests through the gateway. No credentials are shown in the browser."
        actions={
          running ? (
            <button
              type="button"
              onClick={onStopScene}
              className="inline-flex items-center gap-1.5 rounded-lg bg-rose-600 px-3 py-1.5 text-xs font-semibold text-white hover:bg-rose-700"
            >
              <Square aria-hidden="true" className="h-3.5 w-3.5" /> Stop
            </button>
          ) : (
            <Badge tone="success" dot>Ready</Badge>
          )
        }
      >
        {registeredTargets.length === 0 ? (
          <p className="mb-4 rounded-xl border border-amber-200 bg-amber-50 px-4 py-3 text-xs font-medium text-amber-900" role="alert">
            Run buttons are disabled because no target API is registered yet. Add a target before running a scene.
          </p>
        ) : null}
        <div className="grid gap-3 sm:grid-cols-2">
          {SCENES.map((item) => {
            const active = scene?.running && scene.scene === item.id;
            return (
              <div
                key={item.id}
                className={`rounded-xl border p-4 transition ${
                  active
                    ? "border-brand-400 bg-brand-50/70 ring-2 ring-brand-100"
                    : "border-slate-200 bg-slate-50/60"
                }`}
              >
                <div className="flex items-center justify-between gap-2">
                  <p className="text-sm font-semibold text-slate-900">{item.label}</p>
                  <button
                    type="button"
                    disabled={running || effectiveTargetId === null}
                    onClick={() => effectiveTargetId !== null && onStartScene(item.id, effectiveTargetId)}
                    className="inline-flex shrink-0 items-center gap-1.5 rounded-lg bg-slate-900 px-3 py-1.5 text-xs font-semibold text-white transition hover:bg-brand-600 disabled:cursor-not-allowed disabled:bg-slate-300"
                  >
                    <Play aria-hidden="true" className="h-3 w-3" /> {active ? "Running" : "Run"}
                  </button>
                </div>
                <p className="mt-2 text-xs leading-5 text-slate-600">{item.expected}</p>
              </div>
            );
          })}
        </div>

        {totalsScene ? (
          <div className="mt-4 rounded-xl border border-slate-200 bg-white p-4">
            <div className="flex flex-wrap items-center justify-between gap-2">
              <p className="text-xs font-semibold uppercase tracking-wide text-slate-500">
                {running && activeSceneForSelected ? "Live scene counts" : "Last scene totals"}
                {totalsScene.scene ? ` · ${titleCase(totalsScene.scene)}` : ""}
              </p>
              {running && activeSceneForSelected ? <Badge tone="info" dot>Running</Badge> : <Badge tone="neutral">Idle</Badge>}
            </div>
            <div className="mt-3 grid gap-3 sm:grid-cols-2">
              {DEMO_CLIENTS.map((clientId) => {
                const counts = totalsScene.counts[clientId];
                return (
                  <div key={clientId} className="rounded-lg bg-slate-50 px-3 py-2.5 ring-1 ring-slate-200">
                    <p className="text-xs font-semibold text-slate-800">{clientId}</p>
                    <div className="mt-1.5 flex flex-wrap gap-4 text-xs">
                      <span className="text-emerald-700">200s: <strong className="font-mono">{formatInteger(counts?.status200 ?? 0)}</strong></span>
                      <span className="text-rose-700">429s: <strong className="font-mono">{formatInteger(counts?.status429 ?? 0)}</strong></span>
                      <span className="text-slate-500">Total: <strong className="font-mono">{formatInteger((counts?.status200 ?? 0) + (counts?.status429 ?? 0) + (counts?.other ?? 0))}</strong></span>
                    </div>
                  </div>
                );
              })}
            </div>
            {totalsScene?.error || sceneError ? (
              <p className="mt-3 text-xs font-medium text-rose-700" role="alert">
                {totalsScene?.error ?? sceneError}
              </p>
            ) : null}
          </div>
        ) : null}
      </SectionCard>

      <SectionCard
        title="Recent decisions"
        description="Saved in the database, newest first. Survives backend restarts."
        noBodyPadding
      >
        {targetDecisions.length === 0 ? (
          <p className="p-5 text-sm text-slate-500">
            No decisions recorded for {effectiveTargetId ? displayTargetName(target?.targetName, effectiveTargetId) : "this target"} yet.
          </p>
        ) : (
          <div className="table-shell max-h-[28rem] overflow-y-auto">
            <table className="data-table">
              <caption className="sr-only">Recent gateway adaptive decisions</caption>
              <thead className="sticky top-0 z-10">
                <tr>
                  <th scope="col">Time</th>
                  <th scope="col">Decision</th>
                  <th scope="col">Old → New</th>
                  <th scope="col">ML score</th>
                  <th scope="col">Prediction</th>
                  <th scope="col">EWMA RPS</th>
                  <th scope="col">Current RPS</th>
                  <th scope="col">Error rate</th>
                  <th scope="col">Rejection rate</th>
                  <th scope="col">Reason</th>
                </tr>
              </thead>
              <tbody>
                {targetDecisions.map((entry) => {
                  const staleIdle =
                    entry.reason.toLowerCase().includes("idle window") ||
                    (entry.currentRps === 0 &&
                      entry.errorRate === 0 &&
                      entry.rejectionRate === 0 &&
                      entry.prediction === "anomaly");
                  return (
                    <tr
                      key={entry.id || `${entry.timestamp}-${entry.newLimit}`}
                      className={staleIdle ? "bg-slate-50/70 text-slate-400" : undefined}
                    >
                      <td>{formatDateTime(entry.timestamp)}</td>
                      <td>
                        <Badge tone={decisionTone(entry.decision)} dot>
                          {titleCase(
                            entry.decision ||
                              (entry.newLimit > entry.previousLimit
                                ? "INCREASE_LIMIT"
                                : entry.newLimit < entry.previousLimit
                                  ? "DECREASE_LIMIT"
                                  : "KEEP_LIMIT"),
                          )}
                        </Badge>
                      </td>
                      <td className="font-mono">
                        {formatInteger(entry.previousLimit)} → {formatInteger(entry.newLimit)}
                      </td>
                      <td className="font-mono">{formatScore(entry.mlScore)}</td>
                      <td>
                        <Badge tone={staleIdle ? "neutral" : entry.prediction === "anomaly" ? "danger" : "success"}>
                          {entry.prediction ? titleCase(entry.prediction) : EMPTY_VALUE}
                          {staleIdle ? " (last ML score, traffic idle)" : ""}
                        </Badge>
                      </td>
                      <td className="font-mono">{formatRate(entry.ewmaRps)}</td>
                      <td className="font-mono">{formatRate(entry.currentRps)}</td>
                      <td className="font-mono">{formatPercent(entry.errorRate)}</td>
                      <td className="font-mono">{formatPercent(entry.rejectionRate)}</td>
                      <td className="min-w-[16rem] whitespace-normal text-xs leading-5 text-slate-600">
                        {entry.reason}
                      </td>
                    </tr>
                  );
                })}
              </tbody>
            </table>
          </div>
        )}
      </SectionCard>
    </div>
  );
}
