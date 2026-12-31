# PHASE 6D — Adaptive Behaviour Validation and Shared Decision Metadata Design

**Date:** 2026-11-26  
**Branch:** `feature/complete-adaptive-rate-limiter` (HEAD `3cd6a7f`, dirty/untracked preserved)  
**Mode:** Design/investigation only. **No source/config/Docker/.env/code changes made.**  
**Sources:** actual code in `src/main/java/com/example/ratelimiter/**`, `ml-service/app/**`, `application*.yml`, `.env.example`, Phase 6C runtime evidence.

## 1. Executive Summary

- The adaptive loop executes (Phase 6C): real Isolation Forest assessment, EWMA, KEEP_LIMIT/NO_TRAFFIC observed, Redis `rl:limit:current` shared/advancing.
- **Task 1 finding:** Decision rules are conservative and stateful. Increases/decreases require specific multi-window conditions; cooldown, confirmation windows, EWMA baseline, window-sequence reset on restart, and leader-only in-memory status explain why controlled bursts did not produce visible non-KEEP changes in short tests.
- **Task 2 finding:** Shared adaptive **limit** is in Redis (`rl:limit:current`); shared **decision/status metadata** is not. `AdaptiveLimitAdvisor` keeps `lastEvaluationAt/lastDecision/lastAnomaly/lastTraffic` in volatile in-memory fields per instance. Status APIs read local advisor only.
- **Recommendation:** Add a Redis-backed shared adaptive status snapshot written only by the current leader under fence+sequence guards, read by all instances for `/api/adaptive/status` and system-status ML/adaptive metadata. No algorithm/threshold/model change.

## 2. Task 1 — Actual Adaptive Behaviour (Code-Based)

### 2.1 Key Components and Flow

| Component | Role | Code |
|---|---|---|
| `MonitoringService` / `TrafficMetrics` | 30s observation windows, EWMA, publishes `TrafficMetricsDto` after window close | `monitoring/MonitoringService.java`, `monitoring/TrafficMetrics.java`, `monitoring/MonitoringProperties.java` |
| `AdaptiveEvaluationScheduler` | `CompletedWindowListener`; single-flight; leader lock; evaluates pending published windows in sequence order; removes window only after successful evaluation | `adaptive/integration/AdaptiveEvaluationScheduler.java` |
| `RedisAdaptiveEvaluationLock` | Leader lock `rl:adaptive:lock`, monotonic epoch `rl:adaptive:epoch`, fence token `epoch:uuid`, renew/validate/release | `adaptive/lock/RedisAdaptiveEvaluationLock.java` |
| `HttpAnomalyAssessmentProvider` + `AnomalyServiceClient` | Maps traffic to ML features, calls FastAPI `/detect`, records success/failure in `MlEvaluationTracker` | `adaptive/HttpAnomalyAssessmentProvider.java`, `adaptive/client/AnomalyServiceClient.java` |
| `MetricsToFeaturesMapper` | Feature contract: request_rate from window count/duration when available; error_rate=effective client/server excluding 429; burst_ratio=request/ewma or 10.0 when ewma<=0 and traffic>0 else 0 | `adaptive/mapping/MetricsToFeaturesMapper.java` |
| `AdaptiveDecisionEngine` | Deterministic rules, synchronized, CAS updates to `AdaptiveLimitStore` with fence+sequence guards | `adaptive/AdaptiveDecisionEngine.java` |
| `AdaptiveLimitAdvisor` | Cooldown gate, applies/evaluates, stores last decision/assessments in memory, exposes getters | `adaptive/AdaptiveLimitAdvisor.java` |
| `RedisAdaptiveLimitStore` | Shared limit+decision counters in Redis key `rl:limit:current`, Lua CAS, epoch fence, local read-only outage fallback | `adaptive/store/RedisAdaptiveLimitStore.java`, `LimitState.java` |
| `DynamicRateLimiter` | Reads current limit from `AdaptiveLimitStore` on every `tryAcquire`; fixed window counter | `ratelimit/DynamicRateLimiter.java` |

### 2.2 Active Configuration (defaults / prod)

| Setting | Default (`AdaptiveEngineProperties` / `application.yml`) | Prod (`application-prod.yml`) | Effect |
|---|---:|---:|---|
| `adaptive.enabled` | false | `${ADAPTIVE_ENABLED:true}` | Enables advisor/scheduler beans |
| `adaptive.cooldown-seconds` | 10 | `${ADAPTIVE_COOLDOWN_SECONDS:10}` | Advisor skips engine eval if within cooldown of last **actual** evaluation |
| `adaptive.evaluation-lock-ttl-seconds` | 60 | `${ADAPTIVE_EVALUATION_LOCK_TTL_SECONDS:60}` | Redis leader lease TTL |
| `monitoring.observation-interval` | 30s | `${MONITORING_OBSERVATION_INTERVAL:30s}` | Window close/publish cadence |
| `monitoring.ewma-alpha` | 0.3 | `${MONITORING_EWMA_ALPHA:0.3}` | EWMA smoothing; higher=faster reaction |
| `adaptive-rate-limiter.min-limit` | 1 | 1 | Lower clamp |
| `adaptive-rate-limiter.max-limit` | 1000 | 1000 | Upper clamp |
| `adaptive-rate-limiter.initial-limit` | 5 | 5 | Start/recovery target |
| `adaptive-rate-limiter.increase-step` | 10 | 10 | Sustained growth increase |
| `adaptive-rate-limiter.decrease-step` | 10 | 10 | Absolute decrease cap |
| `adaptive-rate-limiter.decrease-fraction` | 0.2 | 0.2 | Relative decrease cap, 20% |
| `adaptive-rate-limiter.recovery-step` | 1 | 1 | Gradual recovery increment |
| `adaptive-rate-limiter.recovery-windows` | 3 | 3 | Normal windows before recovery |
| `adaptive-rate-limiter.anomaly-confirmation-windows` | 2 | 2 | Consecutive candidate anomalies before decrease |
| `adaptive-rate-limiter.growth-confirmation-windows` | 2 | 2 | Consecutive growth windows before increase |
| `adaptive-rate-limiter.high-error-rate-threshold` | 0.1 | 0.1 | Effective client/server error rate |
| `adaptive-rate-limiter.spike-ratio-threshold` | 1.5 | 1.5 | current/ewma spike trigger |
| `adaptive-rate-limiter.growth-ratio-threshold` | 1.2 | 1.2 | current/ewma growth trigger |
| `adaptive-rate-limiter.anomaly-score-threshold` | null | unset | No score gate; boolean anomaly used unless score missing/finite rules apply |
| `adaptive-rate-limiter.anomaly-require-corroboration` | false | false | Anomaly candidate needs no traffic/error corroboration |
| `adaptive-rate-limiter.spike-requires-corroboration` | false | false | Spike can decrease without anomaly/error corroboration |
| `adaptive-rate-limiter.growth-ceiling` | null | unset | Growth ceiling defaults to max-limit |

### 2.3 Decision Rules (exact)

Evaluation entry: `AdaptiveLimitAdvisor.evaluateAndApply` -> cooldown check -> sets `lastEvaluationAt=now` only when engine will run -> `AdaptiveDecisionEngine.evaluate(traffic, anomaly, fence, windowSequence)`.

**Cooldown (`AdaptiveLimitAdvisor.isCooldownActive`):** if `lastEvaluationAt != null` and `Duration.between(lastEvaluationAt, now).seconds < cooldownSeconds`, return `KEEP_LIMIT/COOLDOWN_ACTIVE`, set `lastDecision`, do **not** update `lastEvaluationAt`. This prevents cooldown starvation.

**Engine preconditions/state:**
- Reads `LimitState observed = limitStore.getState()`; baseLimit clamped. Carries counters: `consecutiveNormalWindows`, `consecutiveAnomalousWindows`, `consecutiveGrowthWindows`, `lastProcessedWindowSequence`.
- If `windowSequence != Long.MIN_VALUE && windowSequence <= observed.lastProcessedWindowSequence()` => `KEEP_LIMIT/WINDOW_ALREADY_PROCESSED`, no state mutation.
- Idle window (`isIdleWindow`): `windowRequestCount==0 && (currentRate==null||<=0)` or legacy `currentRate<=0 && totalRequests==0` => `KEEP_LIMIT/NO_TRAFFIC`, resets normal/anomalous/growth to 0, stores sequence.
- `isHighErrorRate`: `effectiveErrorRate >= 0.1` where effective is `clientErrorRate` if present else `errorRate`; non-finite/null => false.

**When anomaly assessment unavailable (`!anomaly.isAvailable()`):**
- If high error => `DECREASE_LIMIT/HIGH_ERROR_NO_ANOMALY_INFO`, normal reset 0, anomalous reset 0, growth reset 0.
- Else => `KEEP_LIMIT/ANOMALY_UNAVAILABLE_CONSERVATIVE_FALLBACK`, keeps `normal`, resets anomalous/growth to 0. No increase.

**When anomaly available:**
- `candidate = anomaly.isAnomalous() && passesScoreGate(anomaly)`.
- `passesScoreGate`: if threshold null => true; if score null/NaN/Infinite => true (fallback to boolean); else `score >= threshold`.
- If `candidate && anomalyRequireCorroboration && !isCorroborated(traffic)` => candidate false.
- `isCorroborated`: high error OR (usable rates, ewma>0, current/ewma >= growthRatioThreshold 1.2).
- `anomalous = candidate ? anomalous+1 : 0`.
- If `candidate && anomalous >= anomalyConfirmationWindows(2)` => `DECREASE_LIMIT/ANOMALY_DETECTED`, normal=0, growth=0.
- Else if high error => `DECREASE_LIMIT/HIGH_ERROR_RATE`, normal=0, anomalous kept, growth=0.
- Else compute rate ratio if `currentRate` and `ewmaRate` usable and `ewmaRate>0`: `ratio=current/ewma`.
- If `ratio >= spikeRatioThreshold(1.5)`: corroborated = `anomaly.isAnomalous() || isHighErrorRate`; if `!spikeRequiresCorroboration || corroborated` => `DECREASE_LIMIT/TRAFFIC_SPIKE`; else `KEEP_LIMIT/TRAFFIC_SPIKE_UNCONFIRMED` (normal kept, anomalous kept, growth reset 0).
- Else if `candidate` (not yet confirmed) => `KEEP_LIMIT/ANOMALY_PENDING`.
- Else if `ratio >= growthRatioThreshold(1.2)`: `growth++`; if `growth >= growthConfirmationWindows(2)` => `INCREASE_LIMIT/SUSTAINED_GROWTH` by `increaseStep(10)` up to `growthCeiling` (`growthCeiling` property or `maxLimit`), normal/anomalous unchanged, growth kept; else `KEEP_LIMIT/GROWTH_PENDING`.
- Else `normal++`; if `baseLimit < initialLimit && normal >= recoveryWindows(3)` => `INCREASE_LIMIT/RECOVERY` by `recoveryStep(1)` up to `initialLimit`.
- Else `KEEP_LIMIT/NORMAL_TRAFFIC`, growth reset 0.

**Decrease magnitude:** `max(1, min(decreaseStep, floor(baseLimit*decreaseFraction)))`. For initial 5: `min(10,floor(1))=1`. For 100: min(10,20)=10. Bounded, gradual. If proposed==baseLimit => `KEEP_LIMIT/AT_MIN_LIMIT`. Increase clamped; at ceiling/max => `KEEP_LIMIT/AT_MAX_LIMIT`.

### 2.4 Task 1 Answers

1. **What exact conditions trigger KEEP_LIMIT?**  
   `COOLDOWN_ACTIVE` (advisor cooldown active). Engine: `WINDOW_ALREADY_PROCESSED`; `NO_TRAFFIC`; `ANOMALY_UNAVAILABLE_CONSERVATIVE_FALLBACK` (no high error); `TRAFFIC_SPIKE_UNCONFIRMED` (spikeRequiresCorroboration true and no corroboration); `ANOMALY_PENDING` (candidate but < confirmation windows); `GROWTH_PENDING` (growth ratio met but < growthConfirmationWindows); `NORMAL_TRAFFIC`; `AT_MIN_LIMIT`; `AT_MAX_LIMIT`.

2. **What conditions trigger an increase?**  
   `SUSTAINED_GROWTH`: anomaly available, not decreased by anomaly/high-error/spike paths, usable rates with `ewma>0`, `current/ewma >= 1.2` for `growthConfirmationWindows=2` consecutive evaluated windows; increase `min(maxLimit,growthCeiling, base+increaseStep)`. `RECOVERY`: after normal++ path, `baseLimit < initialLimit` and `normal >= recoveryWindows(3)`; increase by `recoveryStep(1)` up to `initialLimit`.

3. **What conditions trigger a decrease?**  
   `HIGH_ERROR_NO_ANOMALY_INFO` (anomaly unavailable and effective error >=10%). `ANOMALY_DETECTED` (candidate anomaly confirmed for 2 windows). `HIGH_ERROR_RATE` (effective error >=10%, anomaly available). `TRAFFIC_SPIKE` (ratio >=1.5 and corroboration not required or corroborated). All subject to min clamp/AT_MIN_LIMIT.

4. **Minimum traffic requirements?**  
   Idle window => NO_TRAFFIC, no adaptation. For ratio-based decisions, rates must be usable and `ewmaRate>0`. ML feature mapping uses `windowRequestCount/windowDurationSeconds` when present; `requestCount<0` clamped to 0. No explicit minimum request-count threshold except idle detection and EWMA/rate availability. Very low traffic can produce unstable ratios if EWMA near zero (guarded by `ewma>0`).

5. **How do observation windows and cooldown affect decisions?**  
   Monitoring closes/publishes every `30s` (`monitoring.observation-interval`). Scheduler evaluates published windows in ascending sequence; removes window only after successful evaluation (failed ML => retry next trigger). Single-flight guard prevents overlap. Leader lock required in Redis mode. Advisor cooldown default 10s blocks engine only if last actual evaluation was <10s ago; with 30s windows, rarely blocks. Cooldown does not update `lastEvaluationAt` on skip.

6. **What anomaly score or output is required from Isolation Forest?**  
   FastAPI `/detect` returns `is_anomaly`, `prediction`, `anomaly_score` (higher = more anomalous, unbounded, not calibrated), `model=IsolationForest`. Java `AnomalyAssessment.isAnomalous()` is true when `isAnomaly==true`. Default `anomalyScoreThreshold` is null, so no score gate; if threshold configured, missing/non-finite score falls back to boolean. Model trained on synthetic normal data; contamination 0.05, 200 estimators, random_state 42.

7. **How does EWMA influence the decision?**  
   `TrafficMetrics` maintains `currentRequestRatePerSecond` per closed window; `MonitoringService` updates EWMA with `alpha=0.3`. Decision engine uses `current/ewma` for spike (>=1.5), growth (>=1.2), and anomaly corroboration/growth trend. Feature mapper uses EWMA as burst baseline (`requestRate/ewma`, or 10.0 zero-baseline rule).

8. **What prevents the controlled burst from triggering an increase/decrease?**  
   Evidence-based likely causes: (a) **Window semantics** - decisions run on completed 30s windows; a short burst may not fill a full window or may be split. (b) **Confirmation/counters** - growth needs 2 consecutive growth windows; anomaly decrease needs 2 consecutive candidate anomalies. (c) **EWMA smoothing** - first burst raises ratio, but EWMA moves toward current (alpha 0.3), reducing next ratio; sustained growth requires repeated windows above threshold. (d) **Spike path** - a single spike can trigger `TRAFFIC_SPIKE` decrease immediately (default no corroboration) if ratio>=1.5; but only if anomaly available and not preempted by earlier rules; high error path may also apply. (e) **Cooldown/leader/single-flight** - unlikely at 30s cadence but possible under failures. (f) **Restart/window sequence reset** - `TrafficMetrics.windowSequence` starts at 0 on restart; Redis `lastProcessedWindowSequence` may already be high (e.g. 33). New post-restart windows get sequences 1..N and are treated as `WINDOW_ALREADY_PROCESSED` by engine, so no fresh decision is applied; advisor on non-leader instances remains null. This matches Phase 6C: status null on queried instances while Redis limit key advanced previously. (g) **In-memory status visibility gap** - leader may evaluate, but queried instance returns local null advisor fields.

## 3. Task 2 — Shared Decision Metadata Design

### 3.1 Problem

`AdaptiveLimitAdvisor` keeps `lastEvaluationAt`, `lastAdaptationAt`, `lastDecision`, `lastAnomalyAssessment`, `lastTrafficAssessment` as volatile in-memory fields. `AdaptiveStatusService` and `SystemStatusService` read local advisor/provider state. In multi-instance Redis mode, only leader evaluates; followers and restarted instances report null/stale metadata even though `rl:limit:current` is shared.

### 3.2 Goals / Non-goals

- **Goals:** Consistent adaptive status across instances; preserve existing API fields; leader-only publish; no stale overwrite; restart-visible last decision; safe Redis outage behavior.
- **Non-goals:** No decision algorithm/threshold/model change; no auth weakening; no public deployment; no breaking API shape.

### 3.3 Proposed Redis Key Structure

| Key | Type | Writer | Readers | Purpose |
|---|---|---|---|---|
| `rl:limit:current` (existing) | string `value|version|normal|anomalous|growth|lastProcessedWindowSequence` | leader via Lua CAS | all | Shared limit + decision counters (authoritative) |
| `rl:adaptive:epoch` (existing) | string integer | leader lock acquire (`INCR`) | lock/store CAS | Fencing token |
| `rl:adaptive:lock` (existing) | string `epoch:uuid`, PX TTL | leader lock | leader lock | Leader election/lease |
| `rl:adaptive:status` (new) | string JSON | **elected leader only**, after successful evaluation/application | all instances for status APIs | Shared decision/status metadata snapshot |

**Key naming:** use `RedisRateLimitProperties.keyPrefix` (`rl`) for consistency. Configurable suffix not required initially; can be constant `:adaptive:status`.

### 3.4 JSON Schema (example)

```json
{
  "schemaVersion": 1,
  "publishedAt": "2026-11-26T08:08:15.457349184Z",
  "evaluatorInstanceId": "backend-1:uuid", 
  "leaderFence": 31,
  "windowSequence": 31,
  "lastEvaluationAt": "2026-11-26T08:08:15.457349184Z",
  "lastAdaptationAt": "2026-11-26T08:00:00.000000000Z",
  "currentLimit": 1,
  "decision": {
    "action": "KEEP_LIMIT",
    "previousLimit": 1,
    "appliedLimit": 1,
    "reasonCode": "NO_TRAFFIC",
    "explanation": "No traffic in the latest observation window - maintaining current limit.",
    "evaluatedAt": "2026-11-26T08:08:15.457349184Z"
  },
  "latestAnomaly": {
    "available": true,
    "isAnomaly": false,
    "anomalyScore": -0.123,
    "prediction": "NORMAL",
    "model": "IsolationForest"
  },
  "latestTraffic": {
    "windowSequence": 31,
    "windowStart": "2026-11-26T08:07:45.000Z",
    "windowEnd": "2026-11-26T08:08:15.000Z",
    "windowDurationSeconds": 30.0,
    "windowRequestCount": 0,
    "allowedRequests": 0,
    "rejectedRequests": 0,
    "clientErrorRate": 0.0,
    "currentRequestRate": 0.0,
    "ewmaRequestRate": 0.123
  },
  "latestFeatureVector": {
    "requestRate": 0.0,
    "errorRate": 0.0,
    "burstRatio": 0.0,
    "requestCount": 0
  }
}
```

Notes: include only non-sensitive operational fields already exposed by existing status APIs. No Redis passwords, ML URLs, API keys, raw request bodies. `evaluatorInstanceId` optional diagnostic field.

### 3.5 Atomicity / Concurrency / Leader Interaction

- **Write path:** only `AdaptiveEvaluationScheduler` leader, after `evaluationLock.isValid()/renew()` and after `advisor.evaluateAndApply(...)` returns decision. Before publishing status, confirm lock still valid (same as evaluation flow). Publish status only for successfully evaluated window; on evaluation exception do not publish partial status.
- **CAS guard:** use Lua script for `rl:adaptive:status`:
  - Inputs: expected/current fence, windowSequence, JSON payload, optional TTL.
  - Conditions: if key missing => set. If existing JSON has `leaderFence > fence` => reject (stale leader). If existing `windowSequence > windowSequence` and fence <= existing fence => reject stale/out-of-order. If same fence and older/equal sequence => reject except idempotent same payload optional.
  - This prevents stale leader overwrites and out-of-order publication.
- **Do not merge with `rl:limit:current` CAS blindly:** limit state and status metadata have different concerns. Keep `rl:limit:current` as authoritative limit/counters. Status key is metadata; it may be eventually consistent by milliseconds but must be monotonic by sequence/fence.
- **Sequence source:** use evaluated `TrafficMetricsDto.windowSequence` (the window actually evaluated), not local advisor time.
- **Fence source:** `evaluationLock.fence()` / `FencingContext` from leader lock.

### 3.6 Expiration Policy

- **Recommended:** no TTL by default, or long TTL (e.g. 24h/7d) configurable. Last decision should survive idle periods; NO_TRAFFIC/idle windows are meaningful. If TTL used, refresh on read is not needed; write on each evaluation.
- **Alternative:** keep without TTL because key is small and overwritten. Prefer no TTL for operational visibility; add optional `adaptive.status-ttl` only if needed.

### 3.7 Redis Unavailable / Restart Behaviour

- **Redis unavailable on write:** log warn (rate-limited), keep local in-memory advisor state as current behavior; status API should fall back to local advisor snapshot. Do not fail request path.
- **Redis unavailable on read:** status API falls back to local advisor snapshot; include no fake data. Existing `RedisAdaptiveLimitStore` already has local last-known fallback for limit; status metadata fallback should be similar.
- **Restart:** local advisor memory empty; shared `rl:adaptive:status` remains readable, so instances can report last published decision after restart. This fixes the observed restart visibility gap.
- **Window sequence reset on restart:** `TrafficMetrics.windowSequence` resets to 0 in memory. Engine currently skips windows with sequence <= `lastProcessedWindowSequence` stored in Redis. This is separate from metadata; design should document it. Optionally include `lastProcessedWindowSequence` from Redis limit state in status and expose diagnostic. Fixing sequence monotonicity across restarts is a behavioral change - **not in scope** without approval.

### 3.8 Backward Compatibility

- Keep `AdaptiveStatusDto` fields and endpoint path unchanged. Populate from shared status when available; fall back to local advisor. `lastEvaluationAt`/`lastDecision` become cross-instance consistent.
- `SystemStatusService` can read same shared status snapshot for ML/adaptive decision metadata, while still reporting live ML health check separately.
- No change to `/api/metrics`, `/api/system-status` schema except richer non-null metadata when available.
- If schemaVersion missing/unknown, ignore and fall back safely.

### 3.9 Risks

| Risk | Impact | Mitigation |
|---|---|---|
| Stale leader writes old decision | Wrong status | Lua CAS with fence + windowSequence monotonic guard |
| Status key diverges from limit key | Confusing ops | Publish status after decision application; include currentLimit/appliedLimit; read limit from store as authoritative for currentLimit |
| Redis outage | Missing shared metadata | Fallback to local in-memory advisor; log rate-limited |
| Large payload / sensitive fields | Security/perf | Fixed small JSON, whitelist fields, no secrets/URLs/keys |
| Restart sequence reset causes WINDOW_ALREADY_PROCESSED | No new evaluations until sequence surpasses stored | Document; separate fix requires careful design (persist sequence or rebase). Not part of metadata-only fix |
| Serialization incompatibility | Status parse errors | schemaVersion, tolerant reader, fallback to local/null |

## 4. Task 3 — Implementation Plan (No Code Changes Yet)

### 4.1 Exact Classes/Files to Change

| File | Planned change |
|---|---|
| `src/main/java/com/example/ratelimiter/adaptive/store/AdaptiveStatusStore.java` (new) | Interface for shared status snapshot read/write |
| `src/main/java/com/example/ratelimiter/adaptive/store/RedisAdaptiveStatusStore.java` (new) | Redis JSON get/set with Lua monotonic guard; fallback on Redis failure |
| `src/main/java/com/example/ratelimiter/adaptive/store/InMemoryAdaptiveStatusStore.java` (new, optional) | Local fallback for memory mode/tests |
| `src/main/java/com/example/ratelimiter/adaptive/store/AdaptiveStatusSnapshot.java` (new) | Immutable DTO/record for shared metadata |
| `src/main/java/com/example/ratelimiter/adaptive/AdaptiveLimitAdvisor.java` | After successful evaluation, build snapshot and publish via status store; optionally load shared snapshot on read |
| `src/main/java/com/example/ratelimiter/adaptive/AdaptiveStatusService.java` | Prefer shared snapshot for decision/anomaly/feature/timestamps; keep live currentLimit from limiter/store as authoritative |
| `src/main/java/com/example/ratelimiter/observability/SystemStatusService.java` | Use shared adaptive status metadata where appropriate; keep live ML health check |
| `src/main/java/com/example/ratelimiter/config/RateLimitStoreConfiguration.java` or relevant config | Wire `AdaptiveStatusStore` bean: Redis in redis mode, in-memory otherwise |
| `src/main/java/com/example/ratelimiter/adaptive/integration/AdaptiveEvaluationScheduler.java` | Ensure publish happens only when leader lock valid and evaluation succeeded; pass fence/sequence |
| Tests (new/updated) | Unit tests for store CAS/fallback/serialization; integration tests for two instances/shared status; restart visibility |

### 4.2 Proposed Redis Keys and Data Structure

- `rl:adaptive:status` — JSON string, schemaVersioned.
- Guard fields inside JSON: `leaderFence` (long), `windowSequence` (long), `publishedAt` (ISO instant).
- Lua compare-and-set by existing key payload: reject if stored.fence > incoming.fence; reject if stored.fence == incoming.fence and stored.windowSequence >= incoming.windowSequence. Accept if missing or incoming newer.
- Optional TTL: none initially.

### 4.3 Example Shared Status JSON

See §3.4. Payload mirrors existing `AdaptiveStatusDto` subcomponents to avoid mapping drift.

### 4.4 Changes Required in `AdaptiveLimitAdvisor`

- Add dependency on `AdaptiveStatusStore` (optional/no-op in memory mode).
- On `evaluateAndApply`, after engine evaluation and limit application, when not COOLDOWN_ACTIVE and evaluation completed, construct `AdaptiveStatusSnapshot` and `statusStore.publishIfNewer(snapshot)`.
- Keep in-memory fields as local fallback/cache. On getters, optionally prefer local most recent; `AdaptiveStatusService` should merge shared snapshot for cross-instance visibility.
- Do not publish on COOLDOWN_ACTIVE or failed evaluation.

### 4.5 Changes Required in Redis Storage/Service Classes

- New `RedisAdaptiveStatusStore` using `StringRedisTemplate` and Lua script. Key from `RedisRateLimitProperties.getKeyPrefix()+":adaptive:status"`.
- Parse/write JSON via Jackson `ObjectMapper`.
- Rate-limited warn on Redis failures; return empty/local fallback.
- No write-back of local fallback on recovery.

### 4.6 Changes Required in Status API

- `AdaptiveStatusDto` shape unchanged. `AdaptiveStatusService.snapshot()` should:
  - get shared snapshot if available/newer;
  - for `currentLimit`, prefer authoritative limiter/store value;
  - for `lastEvaluationAt/lastDecision/lastAnomaly/latestFeatureVector/lastAdaptationAt`, use shared snapshot when local advisor is empty or snapshot is newer.
- `SystemStatusService` may expose consistent ML/adaptive metadata from shared snapshot; ML health remains live probe.

### 4.7 Unit and Integration Tests Required

| Test | Purpose |
|---|---|
| `RedisAdaptiveStatusStoreTest` | JSON round-trip, monotonic fence/sequence guard, invalid JSON fallback, Redis exception fallback |
| `AdaptiveLimitAdvisorTest` update | publishes status on successful evaluation, not on cooldown/failure |
| `AdaptiveStatusServiceTest` (new) | returns shared snapshot across instances/fresh advisor; fallback to local |
| `SystemStatusServiceTest` update | uses shared adaptive metadata when available |
| `RedisAdaptiveCoordinationIntegrationTest` extension | two instances see same `lastEvaluationAt/lastDecision` after leader evaluation |
| Restart simulation integration/unit | fresh advisor + Redis status present => non-null status |

### 4.8 Risks and Rollback Strategy

- **Risks:** stale overwrite (mitigated by fence+sequence CAS), schema drift, Redis outage, partial publish after limit update. Sequence-reset-after-restart remains separate behavioral issue.
- **Rollback:** feature-flag or keep fallback path: if `rl:adaptive:status` unreadable/invalid, use existing local advisor fields; remove store bean/use Noop store to revert to current behavior. No data migration required; key can be deleted safely.

## 5. Controlled Experiments (Design Only, Run After Approval)

| Scenario | Setup | Expected by current rules | Pass criteria |
|---|---|---|---|
| Normal/idle | No traffic for >=1 window | `KEEP_LIMIT/NO_TRAFFIC` or `NORMAL_TRAFFIC` depending counters; no increase above initial | Decision reason matches, limit stable |
| Sustained high traffic | Generate steady load over >=3 windows keeping `current/ewma >=1.2`, low errors, anomaly normal | After 2 growth windows: `INCREASE_LIMIT/SUSTAINED_GROWTH` | `lastDecision.action=INCREASE_LIMIT`, reason `SUSTAINED_GROWTH`, currentLimit increases by step up to ceiling |
| Anomalous/error-heavy | Produce effective client/server error rate >=10% over window, or confirmed anomaly signal | `HIGH_ERROR_RATE` / `HIGH_ERROR_NO_ANOMALY_INFO` / `ANOMALY_DETECTED` | Decrease decision, bounded drop, reason recorded |
| Spike | Single-window ratio >=1.5 with default corroboration settings | `TRAFFIC_SPIKE` possible | Decrease or reasoned keep depending signals; verify with captured metrics/anomaly |
| Recovery | After decrease, low stable traffic for >=3 normal windows below initial limit | `INCREASE_LIMIT/RECOVERY` by 1 step/window | Gradual recovery toward initialLimit |

**Experimental controls:** use same client identity, record window sequence/timestamps, capture `/api/adaptive/status` on both backends, Redis `rl:limit:current`, `rl:adaptive:status` (after implementation), and backend logs. Account for 30s observation interval + cooldown + confirmation windows; run each scenario >=3-5 windows.

## 6. Validation Gaps / Blockers

- **Shared metadata not implemented yet** — IMPLEMENTED_NOT_VERIFIED by design.
- **Restart sequence reset** (`TrafficMetrics.windowSequence` in-memory) can cause `WINDOW_ALREADY_PROCESSED` against Redis lastProcessedWindowSequence; needs separate approved fix.
- **No controlled experiment executed in Phase 6D** (design-only phase). Phase 6C observed KEEP_LIMIT/NO_TRAFFIC only.
- **System-status `ml.lastSuccessfulEvaluationAt` is in-memory** in `MlEvaluationTracker`; same cross-instance visibility gap as advisor metadata.

## 7. Recommendation / Next Approval Gate

1. Approve Task 2 shared metadata implementation (Redis `rl:adaptive:status`, leader-only monotonic publish, status read fallback).  
2. Approve a separate small fix for restart window-sequence monotonicity if required for post-restart evaluation continuity.  
3. After implementation, run controlled Docker experiments in §5 and produce Phase 6E runtime verification report with command evidence.

**No code/config/Docker/.env changes were made. Waiting for explicit approval before implementation.**
