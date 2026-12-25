# Verification Report — Redis Integration and Release Validation

Date: 2026-11-18
Branch under preparation: `feature/complete-adaptive-rate-limiter`
Project: **AI-Driven Adaptive API Rate Limiter**

## Scope

This report records verification of the opt-in Redis integration, the full-stack functional behavior and the latest automated test runs for the release PR.

No application algorithms, thresholds, API contracts or Redis behavior were changed for Git preparation. The default in-memory mode remains the default; Redis mode is opt-in.

> **Document status:** This is a dated historical verification record. Several runs below used the historical `monitoring.observation-interval=2s` configuration and are not the frozen research-paper experiment (`evaluation/profile-freeze.json`, 30s canonical profile) or the current 30-second local gateway demonstration. Current reproduction commands and limitations are in [`README.md`](README.md).

## Latest Test Results (2026-11-18)

These results supersede the earlier Phase 4A counts listed below.

| Suite | Command/scope | Result |
|-------|---------------|--------|
| Java (Redis available) | Full Maven suite with local Redis on `6380` | **35 suites, 187 tests, 0 failures, 0 errors, 0 skipped** |
| Java (Redis unavailable) | Full Maven suite without Redis | **35 suites, 187 tests, 177 passed, 0 failures, 0 errors, 10 skipped** |
| Focused Redis integration | Redis-only rerun against local Redis on `6380` | **26 tests, 0 failures, 0 errors, 0 skipped** |
| Python ML service | `python -m pytest -q` in `ml-service/` | **76 passed** (1 third-party deprecation warning) |
| Frontend tests | `npm test` in `frontend/` | **7 files, 23 tests passed** |
| Frontend typecheck | `npm run typecheck` in `frontend/` | Passed |
| Frontend build | `npm run build` in `frontend/` | Passed |
| Evaluation framework | `pytest evaluation/tests -q` | **37 passed** |

The Java “without Redis” run discovered the same `187` tests as the Redis-enabled run; `10` Redis-dependent tests skipped when Redis was unavailable. The Redis-enabled run executed all `187` tests. The focused Redis-only rerun reported `26 passed`.

## Earlier Results (2026-11-14, retained for traceability)

| Suite | Result |
|-------|--------|
| Java with local Redis | **144 tests, 0 failures, 0 errors, 0 skipped** (28 suites) |
| Java without Redis | **134 passed, 0 failures, 0 errors, 10 skipped** |
| Redis integration only | **10 tests, 0 failures, 0 errors, 0 skipped** |
| Python ML service | **76 passed** |
| Evaluation framework | **37 passed** |

Do not add earlier and later counts together; they are separate runs from different project phases.

## Redis Coverage

Automated integration tests verify:

- Atomic shared counter increments across limiter instances.
- TTL expiry aligned with the fixed window plus grace period.
- Reset/delete behavior for prefixed counter keys.
- Shared adaptive limit visible to multiple limiter instances.
- Leader lock acquisition, contention, TTL expiry and safe release.
- Fail-open local fallback and fail-closed rejection behavior.
- Last-known adaptive limit retention when Redis is unavailable.
- Conditional bean selection for `memory` vs `redis`.

## Redis Live Demo (2026-11-18)

A two-instance live demo was run with local Redis `localhost:6380` and shared prefix `rl-demo-20261118`.

- Backend `8080` ran in Redis mode.
- A temporary backend `8081` ran with the same Redis configuration and key prefix.
- Both instances reported:
  - `store=REDIS`
  - `status=ready`
  - detail `Redis PING succeeded.`
  - fallback `OPEN`
- A single client alternated requests between `8080` and `8081`.
- The shared fixed-window counter allowed `4` requests and rejected `6` with HTTP `429`.
- The adaptive limit changed from `5→4` during the burst due to `TRAFFIC_SPIKE`; this was expected.
- Both instances later reported the same current limit (`3`), confirming shared adaptive-limit storage.
- The dashboard DOM/screenshot showed `Redis store`, `Redis PING succeeded.`, `Store configuration REDIS`, and no Redis-backed history persistence claim.
- The temporary `8081` backend was stopped after the proof.

Evidence logs and screenshots are kept in a local temporary evidence directory and are intentionally not staged in the repository.

## Full-Stack Functional Verification (2026-11-18)

- All services reachable: backend `8080`, frontend `5173`, ML `8000` → HTTP `200`.
- Six dashboard pages rendered: Overview, Rate Limiting, Traffic Monitoring, Anomaly Detection, Adaptive Decisions, System Status.
- Rate limiting verified:
  - At limit `5`, `5` requests allowed then HTTP `429`.
  - At adaptive limit `4`, `4` requests allowed then HTTP `429`.
- EWMA verified:
  - `119` consecutive observation pairs.
  - α=`0.3`.
  - Maximum recurrence error `1.11022302462516E-16`.
  - Metrics and status agreed with the latest history sample.
- ML verified:
  - `/health`, `/model/info`, `/detect` responded.
  - Normal score: `0.5633162533577502`.
  - Extreme anomaly score: `0.82350943484316`.
  - Invalid payload returned HTTP `422`.
  - Backend anomaly vector mirrored direct `/detect` with score difference `0`.
- Adaptive decisions:
  - `120` observations.
  - `4 DECREASE_LIMIT`, `116 KEEP_LIMIT`.
  - Observed path `5→4→3→2→1`.
- CSV exports:
  - Traffic, anomaly, decision and correlation CSVs included BOM and correct headers.
  - Each had `120` data rows.

## Phase 4B Verification Record (2026-11-19)

This section records Phase 4B dashboard verification only. Earlier phase results and historical evidence above are retained unchanged. Phase 4B counts are separate runs and must not be added to the earlier totals.

### Automated tests and build checks

- Chart normalization fix added in `frontend/src/lib/dashboardHistory.ts`: null, undefined, non-finite and subnormal chart values are normalized to `0` before Recharts receives them. This prevents the `getNiceTickValues([0, Number.MIN_VALUE])` division-by-zero crash caused by EWMA underflow.
- Regression tests added in `frontend/src/lib/dashboardHistory.test.ts` cover positive and negative subnormal values, non-finite and missing values, zero and normal finite values, and existing mapping behavior.
- Focused chart regression tests: **9/9 passed**.
- Full frontend test suite: **43/43 tests passed across 9 files**.
- Frontend typecheck: **passed**.
- Production build: **passed**.
- `git diff --check`: no whitespace errors; only existing LF-to-CRLF warnings for modified working-tree files.

### Live browser observations

- Existing services were reused: frontend on `5173`, Spring Boot backend on `8080`, Python ML service on `8000`.
- Health, metrics, history, adaptive status, system status and proxied ML health checks returned HTTP `200`.
- Isolated headless Chrome (`HeadlessChrome/157.0.0.0`) loaded all six dashboard routes: Overview, Rate Limiting, Traffic Monitoring, Anomaly Detection, Adaptive Decisions and System Status.
- Overview rendered `3` Recharts SVGs and `2` area paths; Traffic Monitoring rendered `10` Recharts SVGs and `5` area paths. Neither page reproduced the subnormal-value Recharts crash.
- Anomaly Detection rendered `2` Recharts SVGs; Adaptive Decisions rendered `3` Recharts SVGs; System Status rendered the expected dependency sections; Rate Limiting rendered `2` Recharts SVGs.
- Static and Adaptive Rate Limiting views were checked through browser tab clicks:
  - Static view showed `Static limiter configuration`, `Limit observations`, `Limit paths` and the inactive-view notice.
  - Adaptive view showed `Adaptive limit timeline` and `Controller timing`.
- Browser event totals for the six-route suite: `0` console errors, `0` JavaScript exceptions, `0` log errors, `78` API responses and `30` `net::ERR_ABORTED` navigation cancellations. The aborts were navigation cancellations and were not page, API or JavaScript failures.
- Automated route assertions recorded DOM text, chart counts, API statuses and browser events. They are **not** full visual verification; screenshots were captured as evidence but were not manually reviewed pixel-by-pixel in this record.

### Simulated scenarios

- Traffic dataset checks were **simulated** by intercepting `/api/history` with CDP Fetch interception; no backend data was modified:
  - Empty dataset: `0` charts, `emptyState=true`, `Showing 0 of 0 traffic windows`.
  - Zero dataset: `10` charts, `3` traffic charts, `Showing 3 of 3 traffic windows`.
  - Normal dataset: `10` charts, `3` traffic charts, `Showing 3 of 3 traffic windows`.
  - All three dataset scenarios reported `0` console errors, `0` JavaScript exceptions and `0` log errors.
- Outage/recovery was **simulated** with intercepted HTTP `503` responses carrying `x-backend-unavailable: true`; the backend process was not stopped.
- During the simulated outage, Overview displayed `Backend offline`, the backend-unavailable message and `Retry now`; `15` API responses were intercepted with `503`.
- After the simulated failure was removed, Overview returned to `Backend connected` with `3` charts without navigation or reload in about `10.46s` (`08:56:52.950Z` to `08:57:03.410Z`).
- The simulated outage produced expected browser network log noise for the intercepted `503` responses, but `0` JavaScript exceptions were reported.

### Phase 4B evidence

Evidence files are retained locally outside the repository and are intentionally not staged. The retained artifacts are `suite-result.json`, `datasets-result.json`, `offline-sim-result.json`, `rate-tabs-result.json` and screenshots named `overview.png`, `traffic-monitoring.png`, `rate-limiting-static-view.png`, `rate-limiting-adaptive-view.png`, `traffic-empty.png`, `traffic-zero.png`, `traffic-normal.png`, `overview-simulated-offline.png` and `overview-simulated-recovered.png`.

### Phase 4B remaining limitations / not verified

- Genuine backend-generated HTTP `500` was **not verified**.
- Actual backend process termination and restart were **not performed** in this run.
- The outage/recovery test used intercepted HTTP responses and is **simulated only**; it is not an end-to-end backend lifecycle test.
- Automated route assertions are DOM/API assertions and are **not** full visual verification.
- No screenshots were captured for `/anomalies`, `/decisions` or `/system-status`; those routes have DOM and API evidence in `suite-result.json` only.

### Phase 4B final status

Phase 4B dashboard verification reached the current milestone with the verified results above recorded as passed observations. The remaining limitations are explicitly open/not verified and are not marked as passed.

## Environment Notes

- OS: Windows.
- Java 17; Spring Boot 3.5.16.
- Redis integration tests prefer Testcontainers when Docker is available.
- Docker Desktop was unavailable during the historical 2026-11-18 run, so a local Redis instance on port `6380` was used via `REDIS_HOST`/`REDIS_PORT`. Current CI uses disposable Testcontainers when Docker is available.
- When neither Docker nor Redis is available, Redis integration tests skip rather than fail.
- Python ML service ran on port `8000`; React dashboard ran on port `5173`.

## Known Limitations

- `rate-limit.store=memory` remains the default; Redis mode is opt-in.
- Dashboard history is bounded and persisted in the configured relational database (H2 file mode by default); it survives backend restarts. It is not Redis-backed.
- Adaptive evaluation uses the leader instance's local monitoring snapshot. Cluster-wide metric aggregation is **not** implemented.
- During fail-open Redis outages, counters fall back to per-instance state; distributed guarantees do not apply while degraded.
- No dedicated Redis health endpoint is exposed; `GET /api/system-status` reports store status.
- The `X-Client-Id` header is not authenticated; unsafe IDs are hashed for storage and in-memory client state is bounded with LRU eviction.
- In the historical `monitoring.observation-interval=2s` verification configuration with `dashboard-history.max-records=120`, retained history spans about four minutes, so a minimum five-minute UI filter cannot exclude older rows in that configuration. This does not apply to the current 30-second default.
- The Vite dev proxy may return HTTP `500` when the backend is stopped, producing a less precise UI error than a direct network-unreachable failure.
- Docker/Testcontainers Redis integration was exercised in the 2026-12-03 full-suite run; production-style multi-instance deployment remains unverified.
- The ML model is trained on synthetic data; false positives are possible.
- Evaluation traces are synthetic/open-loop only, not production traffic or real incidents.

## Phase 1 P0-4 Evaluation Validity Clarification (2026-11-20)

Historical evaluation artifacts under `evaluation/results/` were preserved unchanged. They remain useful as historical evidence, but they are **not** validation evidence for the current working tree or current HEAD (`3cd6a7f3b04062cbb01246081d0a48f9785e19ab`).

### Stale commit linkage

- `evaluation/results/phase7-repeated/manifest.json:700` records `git_commit = d7c3d1c76f5c3189e7105bd6b0b3f1702971454b` on branch `feature/phase5-functional-integration`; `generated_at` is `2026-11-12T06:34:55.891669+00:00`.
- `evaluation/results/phase7-verification/manifest.json:81` records the same old commit; `generated_at` is `2026-11-11T13:19:22.005402+00:00`.
- Both predate the current HEAD and the Phase 1 P0 fixes. Do not report their detection or comparison metrics as verified for this release.

### Report-only repetition caveat

`phase7-repeated` used the command recorded at `evaluation/results/phase7-repeated/manifest.json:27`:

`python evaluation/runner.py --report-only --repetitions 20 --output-dir evaluation/results/phase7-repeated`

The manifest also records `report_only = true`, `repetitions = 20`, and `run_count = 160`. These are 20 repetitions aggregated from previously written raw run records, not 20 fresh live executions of the current build.

### Training/evaluation distribution mismatch

- `ml-service/app/detector.py:66-76` centers synthetic normal training traffic near `request_rate = 20.0` with `sigma = 0.4`, while also including idle/low-rate windows.
- The historical evaluation trace generator used by those manifests produced normal traffic at `2.0 rps`, legitimate burst traffic at `8.0 rps`, and error-heavy traffic at `3.0 rps` with a `2s` observation interval — far below the main normal-training center.
- Those historical metrics are confounded by a training/evaluation distribution mismatch and must not be used as proof of detection quality. The current `evaluation/traffic.py` now uses the canonical 30-second / 20 RPS normal profile matching `evaluation/profile-freeze.json`, but no fresh comparative study has been regenerated from it; the frozen model and profile remain unchanged.

### Test evidence discrepancies found before Phase 1

- Parsed stale `target/surefire-reports` XML showed `35 suites, 190 tests, 0 failures, 0 errors, 10 skipped`, while `VERIFICATION.md:19` claimed `187` tests. `target/` is build output and is not release evidence.
- `frontend/node_modules/.vite/vitest/results.json` showed `9` files with `failed = false`; it does not independently confirm the claimed `23` test count.

### Focused Phase 1 regression evidence

These are focused reruns for the P0 fixes, not a fresh full release suite:

| Issue | Focused scope | Result |
|-------|---------------|--------|
| P0-1 adaptive shared state | 8 suites | 70 tests, 0 failures, 0 errors, 2 skipped |
| P0-2 client identity and bounded state | 6 suites | 31 tests, 0 failures, 0 errors, 0 skipped |
| P0-3 Redis degradation visibility | 10 suites | 51 tests, 0 failures, 0 errors, 7 skipped |

Redis-dependent integration tests skipped because Docker/Redis was not available in the focused runs; no existing Redis service or data was touched.

### Final Phase 1 verification (2026-11-20)

- Full backend suite: **39 suites, 207 tests, 0 failures, 0 errors, 10 skipped**; skips were Redis-dependent integration tests.
- Frontend typecheck (`npm run typecheck`): passed.
- `git diff --check`: no whitespace errors; only existing LF-to-CRLF warnings for modified working-tree files.
- No historical evaluation artifact was modified.

### Reproducible verification procedure for a future clean checkout

1. Record `git rev-parse HEAD`, Java version, Python version, Node version, and whether Redis/Docker is available.
2. Run backend tests from the repository root with `./mvnw test` (Windows: `.\mvnw.cmd test`). For Redis integration, use an isolated Redis instance via `REDIS_HOST`/`REDIS_PORT`; do not flush or reuse existing data.
3. Run ML tests with `python -m pytest -q` from `ml-service/`.
4. Run frontend checks with `npm test`, `npm run typecheck`, and `npm run build` from `frontend/`.
5. Run evaluation framework tests with `python -m pytest evaluation/tests -q`.
6. For new evaluation evidence, use a new output directory, a fresh non-`--report-only` run, an explicit commit, an explicit seed, the same observation interval in backend/ML/evaluation, and a training distribution that matches the evaluated normal traffic profile.

### P0-4 conclusion

No historical artifact was overwritten and no fresh evaluation study was performed in this P0 fix. Current claims must be limited to source tests, focused regression evidence, and the earlier separately dated verification records; research-performance claims require a new reproducible run under the aligned configuration above.

## Current Working-Tree Verification (2026-12-03)

Scope: saved API targets, outbound probes, paced traffic runs, durable dashboard history, and per-target limit recommendations with explicit apply.

| Check | Result |
|---|---|
| `.\mvnw.cmd test` | exit `0`; `56 suites`, `319 tests`, `0 failures`, `0 errors`, `0 skipped` |
| `npm run typecheck` | exit `0` |
| `npm test -- --run` | exit `0`; `10 files`, `56 tests` |
| `npm run build` | exit `0`; `Vite v6.4.6`, `2104 modules`, built in `38.11s` |

Target recommendation behaviour is rule-based and advisory: it analyzes at most the latest five completed runs, requires at least ten attempts before acting, and changes a limit only when the user explicitly calls the apply endpoint. Python ML and evaluation suites were not rerun in this verification pass.

## API Gateway Verification (2026-12-05)

Scope: public `/gateway/{targetId}/**` forwarding, client authentication, client-scoped target limits, SSRF re-validation, response relay, gateway metrics recording, PATCH support, and the new dashboard gateway page.

| Check | Result |
|---|---|
| `.\mvnw.cmd -q -DskipTests compile` | exit `0` |
| Focused backend tests: `TargetRateLimiterTest`, `ApiTargetControllerIntegrationTest`, `TrafficRunControllerIntegrationTest`, `TargetRecommendationIntegrationTest`, `RateLimitingHttpTest`, `ApiGatewayIntegrationTest` | exit `0`; `37 tests`, `0 failures`, `0 errors` |
| `ApiGatewayIntegrationTest` | `9 tests` passed against a local `com.sun.net.httpserver.HttpServer` stub |
| `npm run typecheck` | exit `0` |
| `npx vitest run` | `63 tests` passed; `proxyError.test.ts` hit a `15000ms` hook timeout under full parallel load but passed `5/5` when rerun alone |
| New frontend tests: `gatewayClient.test.ts`, `GatewayPage.test.tsx` | `7 tests` passed |
| `npm run build` | exit `0`; `Vite v6.4.6`, `2105 modules`, built in `44.28s` |

Gateway behaviour exercised: forwarding success, client-scoped static limit with relayed rate-limit headers, gateway `429` without upstream call, invalid API key `401`, missing client `401`, unknown target `404`, unsupported method `405`, oversized body `413`, upstream `404`/`429`/`500`, connection refusal/timeout `502`, `X-Gateway-Error` distinctions, latency/target headers, and real traffic recorded into monitoring.

Not verified in this pass: the full backend suite was not rerun end to end; two-backend Redis gateway enforcement, gateway behaviour while the ML service is unavailable, and private-network blocking with `app.outbound.allow-unsafe-targets=false` remain unit-tested rather than end-to-end. Per-target automatic adaptive enforcement is not implemented.

## Full Architecture Rerun (2026-12-05, final)

Scope: complete backend, ML, evaluation and dashboard verification after the API gateway and dashboard polish.

| Suite | Command | Result |
|---|---|---|
| Backend | `.\mvnw.cmd clean test` | exit `0`; **331 tests**, `0 failures`, `0 errors`, `0 skipped`, `9:31 min` |
| ML service | `python -m pytest -q` (ml-service venv) | **76 passed**, 1 dependency deprecation warning |
| Evaluation harness | `python -m pytest evaluation\tests -q` | **37 passed** |
| Frontend tests | `npx vitest run --no-file-parallelism` | **12 files, 63 tests passed** (clean pass, sequential run avoids the earlier parallel hook-timeout flake) |
| Frontend typecheck | `tsc --noEmit` | exit `0` |
| Frontend build | `npm run build` | exit `0`; `Vite v6.4.6`, `2105 modules`, `25.77s` |

Dashboard gateway polish included: per-method colour coding, effective target/limit/algorithm summary, absolute gateway URL preview, copy-as-cURL, pretty-printed JSON bodies, and a Body/Headers response viewer backed by captured response headers.

Final known gateway gaps: per-target automatic adaptive enforcement is not implemented (gateway enforces the operator's per-target limit and feeds the global monitoring/EWMA/ML pipeline); two-backend Redis gateway enforcement, gateway behaviour with the ML service unavailable, and private-network blocking with `app.outbound.allow-unsafe-targets=false` remain unit-tested rather than end-to-end.
