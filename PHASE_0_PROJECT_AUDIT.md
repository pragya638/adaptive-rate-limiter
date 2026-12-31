# Phase 0 — Complete Project Audit

**Project:** AI-Driven Adaptive API Rate Limiter  
**Audit date:** 2026-11-24  
**Repository state:** branch `feature/complete-adaptive-rate-limiter`, HEAD `3cd6a7f`, with many modified and untracked files. This report audits the **current working tree**, not only the committed baseline.  
**Constraints honoured:** no source/config/doc file was modified except this report; no dependencies were installed; no Docker was installed/started; no Git operation changed history; no tests were executed by this audit. Evidence comes from source files, saved test reports/caches, build artifacts, and verification records.

## Detected technologies and versions

| Layer | Technology / version | Evidence |
|---|---|---|
| Backend | Java 17, Spring Boot 3.5.16, Maven, Spring Web, Validation, Spring Data Redis/Lettuce (BOM-managed), Testcontainers (BOM-managed, test scope) | `pom.xml:7-53` |
| Build wrapper | Maven Wrapper 3.3.4, Maven 3.9.16 | `.mvn/wrapper/maven-wrapper.properties:1-3` |
| ML service | FastAPI 0.143.3, Uvicorn 0.54.0, scikit-learn 1.9.1, NumPy 2.5.4, Pydantic 2.14.1, pytest 9.1.1, httpx 0.28.1; local venv Python 3.14.2 | `ml-service/requirements.txt:5-11`; `ml-service/.venv/pyvenv.cfg:1-5` |
| Frontend | React 19, React Router 7.1.1, TanStack Query 5.66, Recharts 2.15, Vite 6.0.7, TypeScript 5.7.2, Vitest 2.1.8, Tailwind 3.4.17, jsdom 25 | `frontend/package.json:6-36`; `frontend/package-lock.json` |
| Redis | Client configured via `spring.data.redis`; opt-in store mode. Historical live test used local Redis 5.0.14.1 on port 6380; Docker was unavailable. | `application.yml:9-14,47-51`; `VERIFICATION.md:166-168` |
| Evaluation | Custom Python harness, deterministic synthetic/open-loop traffic, 30 s observation interval, seed 2026 | `evaluation/runner.py:66-111`; `evaluation/profile-freeze.json:2-21` |

## Phase-wise and component audit

| Phase | Component | Status | Evidence | Issue | Required action |
|---|---|---|---|---|---|
| 1 | Application startup | VERIFIED | `AdaptiveRateLimiterApplication.java:8-15`; `pom.xml:56-62`; 42 saved Surefire reports cover Spring contexts; `target/adaptive-rate-limiter-0.1.0.jar` exists | Two `Clock` beans are declared (`RateLimitConfiguration.java:19-22`, `MonitoringConfig.java:11-14`); current tests pass, resolution relies on parameter-name matching. | Add `@Primary`/qualifier or one shared bean before deployment. |
| 1 | Controllers and API endpoints | VERIFIED | `DemoController.java:17-26`, `HealthController.java:12-23`, `MetricsController.java:10-22`, `AdaptiveStatusController.java:11-24`, `SystemStatusController.java:11-24`, `DashboardHistoryController.java:11-24`; 24 Spring Boot integration test methods across 7 files | `/api/health` is static `UP` and does not check Redis/ML (`HealthController.java:16-23`). | Add readiness/liveness checks (see health row). |
| 1 | `RateLimitFilter` | VERIFIED | `RateLimitFilter.java:61-71,74-139`; `web/RateLimitingHttpTest.java` (8 methods) and `RateLimitFilterDegradationTest.java` (3 methods) passed in saved reports | `/api/metrics` is excluded by `shouldNotFilter`, so the special case at `77-78` is redundant but harmless. | No functional change required. |
| 1 | Client identity validation | VERIFIED | `ClientIdentityValidator.java:26-43`; `ClientKey.java:17-57`; `config/ClientIdentityProperties.java`; 11 dedicated tests passed | Default config allows 7 hardcoded IDs without API key and sets `api-keys: {}` (`application.yml:35-46`). Anyone can claim those IDs. | Make allowlist/API keys environment-driven; remove test IDs from production configuration. |
| 1 | Static rate limiting | VERIFIED | `StaticRateLimiter.java:21-71`; `StaticRateLimiterTest.java` (6 methods); `RateLimitingHttpTest.java` | Fixed-window boundary uses wall clock; expected for this design. | None. |
| 1 | Dynamic rate limiting | VERIFIED | `DynamicRateLimiter.java:65-80`; `DynamicRateLimiterTest.java` (10 methods); `AdaptiveEnabledIntegrationTest.java` | Limit read (`67`) and counter increment (`71`) are not one atomic operation; brief inconsistency is possible during concurrent limit changes. | Accept/document, or use a Lua read-limit-and-increment path if strict boundary semantics are required. |
| 1 | HTTP 429 response | VERIFIED | `RateLimitFilter.java:100-114,154-167`; `RateLimitingHttpTest.java:85-101` | 429 includes `Retry-After` and JSON body; fail-closed degradation returns 503 instead (`176-189`). | No change required. |
| 1 | Request metrics | VERIFIED | `RateLimitFilter.java:77-138`; `TrafficMetrics.java:40-181`; monitoring tests (28 methods) passed | Degraded fail-open rejections are counted as rate-limit rejections (`RateLimitFilter.java:100-107`), which can skew adaptive/error analytics. | Record degraded fail-open rejections separately or exclude from rate-limit rejection metric. |
| 2 | Redis connection configuration | VERIFIED | `application.yml:9-14`; `RateLimitStoreConfiguration.java:28-71`; 17 Redis-dependent integration tests passed with 0 skips in saved reports | Host/port placeholders exist; no auth, TLS, DB, pool, cluster/sentinel, or Redis server deployment config. | Add production Redis config and deploy Redis as a managed service/container. |
| 2 | Request counters | VERIFIED | `RedisCounterStore.java:30-39,67-86,152-162`; `RedisCounterStoreIntegrationTest.java` (6 methods) | `reset()` uses `KEYS prefix:fw:*` (`90-101`), O(N) and unsafe on large keyspaces. | Restrict reset to admin/test or replace with `SCAN`. |
| 2 | Current adaptive limit state | VERIFIED | `RedisAdaptiveLimitStore.java:77-119,121-158`; `RedisAdaptiveLimitStoreTest.java` (9 methods); `RedisAdaptiveCoordinationIntegrationTest.java` (4 methods) | State is pipe-delimited string; no TTL by design. | Document persistent-key lifecycle and namespace cleanup policy. |
| 2 | Atomic operations | VERIFIED | Lua scripts: `RedisCounterStore.java:30-39`, `RedisAdaptiveLimitStore.java:29-54`, `RedisAdaptiveEvaluationLock.java:31-60`; integration tests cover shared counters/state/fencing | Lua parsing assumes well-formed numeric fields; malformed external writes can produce local fallback state (`RedisAdaptiveLimitStore.java:129-149`). | Protect Redis keys from external writers; add a state schema guard if needed. |
| 2 | TTL and expiration | VERIFIED | Counter TTL is set only on first increment: `RedisCounterStore.java:30-35,156-162`; lock TTL: `RedisAdaptiveEvaluationLock.java:35,74-78`; integration tests cover expiry | Adaptive limit key has no TTL (`RedisAdaptiveLimitStore.java:78-119`). | Accept as persistent control state; monitor/clean stale prefixes. |
| 2 | Shared decision state | VERIFIED | `LimitState.java`; `AdaptiveDecisionEngine.java:71-84,206-219`; `RedisAdaptiveCoordinationIntegrationTest.java` | Cluster-wide traffic metrics are not aggregated; only the leader's completed windows are evaluated (`README.md:486`). | Add shared metric aggregation only if multi-instance accuracy is required. |
| 2 | Fencing and concurrency | VERIFIED | `RedisAdaptiveEvaluationLock.java:31-60,81-165`; `FencingContext.java:7-25`; `AdaptiveEvaluationScheduler.java:91-146`; lock/coordination tests passed | `AdaptiveDecisionEngine.reset()` writes with fence `0` (`AdaptiveDecisionEngine.java:346-351`), bypassing the CAS epoch check (`RedisAdaptiveLimitStore.java:47-50`). | Make reset fenced or explicitly admin-only/single-instance. |
| 2 | Redis failure behaviour | PARTIALLY_IMPLEMENTED | Fail-open/fail-closed: `RedisCounterStore.java:67-85`; adaptive last-known fallback: `RedisAdaptiveLimitStore.java:77-119`; filter 503: `RateLimitFilter.java:108-112,176-189`; unit tests passed | No automated full HTTP + real Redis outage test; no live lock-outage evaluation test. | Add an HTTP-level Redis outage test with configured `rate-limit.store=redis`. |
| 3 | Metrics collection | VERIFIED | `RateLimitFilter.java:77-138`; `TrafficMetrics.java:40-59`; `TrafficMetricsTest.java` (7 methods) | Pre-filter identity failures are recorded as `otherError` before any limiter decision. | Confirm that this is intended analytics semantics. |
| 3 | Monitoring-window completion | VERIFIED | `TrafficMetrics.java:61-100`; `MonitoringService.java:72-99`; `MonitoringServiceTest.java` (10 methods), concurrency tests (3 methods) | Actual elapsed time is used when a tick runs late (`TrafficMetrics.java:79-94`). | No change required. |
| 3 | EWMA calculation | VERIFIED | `EwmaCalculator.java:17-31`; `MonitoringService.java:86-91`; `EwmaCalculatorTest.java` (5 methods) | Alpha is validated in `MonitoringService.java:51-55`. | No change required. |
| 3 | Traffic trend calculation | PARTIALLY_IMPLEMENTED | Current/EWMA ratio: `AdaptiveDecisionEngine.java:123-126,275-285` | No separate trend component; trend is only a ratio used for spike/growth/corroboration. | Accept as design or add an explicit, tested trend abstraction if required by specification. |
| 3 | `MetricsToFeaturesMapper` | VERIFIED | `MetricsToFeaturesMapper.java:19-65`; `MetricsToFeaturesMapperTest.java` (8 methods) | Feature contract matches Python: `request_rate`, `error_rate`, `burst_ratio`, `request_count` (`schemas.py:19-70`). | No change required. |
| 3 | Scheduler behaviour | VERIFIED | `MonitoringService.java:72-109`; `CompletedWindowStore.java:41-59`; `AdaptiveEvaluationSchedulerTest.java` (15 methods), lock tests (4 methods), concurrency test (3 methods) | ML call is synchronous inside the monitoring listener (`AdaptiveEvaluationScheduler.java:86-89,161`), so slow ML delays later ticks. Buffer drops oldest after 64 windows (`CompletedWindowStore.java:23,45-49`). | Move ML call to a dedicated executor or increase/observe buffer depth under load. |
| 4 | FastAPI application startup | VERIFIED | `ml-service/app/main.py:30-65,105-155`; Python tests passed in saved record (`VERIFICATION.md:22`) | Model is fitted in lifespan (`main.py:43-54`); startup time grows with training samples. | Add an explicit startup timeout/readiness probe. |
| 4 | Isolation Forest model loading | NOT_IMPLEMENTED | `ml-service/app/main.py:43-54`; `detector.py:224-233,300-323`; no `.pkl/.joblib/.model` artifact under `ml-service` | Requirement mentions model loading; implementation only trains a deterministic synthetic model at startup (`detector.py:235-298`). | Add persisted model artifact + load path, or formally accept synthetic startup training. |
| 4 | Model training and inference | VERIFIED | `detector.py:300-323,328-375`; `test_detector.py` tests passed | Model quality is synthetic-only; no real-traffic accuracy evidence. | Train/validate on representative traffic before claiming detection quality. |
| 4 | Request/response schemas and validation | VERIFIED | `schemas.py:19-116`; `main.py:84-102`; non-finite sanitization at `68-81,100-102`; `test_api.py` tests passed | Schema forbids extra fields and validates ranges/non-finite values. | No change required. |
| 4 | Java → Python HTTP client | VERIFIED | `AnomalyServiceClient.java:21-74`; `HttpAnomalyAssessmentProvider.java:38-65`; `AnomalyServiceClientTest.java` (4 methods) | Tests use a JDK `HttpServer` stub, not real FastAPI (`AdaptiveMlIntegrationTest.java:37-46,69-109`). | Add one real Java → live FastAPI smoke test. |
| 4 | Java-side error handling | PARTIALLY_IMPLEMENTED | `HttpAnomalyAssessmentProvider.java:54-64` converts IO/Runtime/interrupted failures to `unavailable()`; `AdaptiveDecisionEngine.java:92-103` applies conservative fallback | Scheduler documentation claims failed ML calls are kept for retry (`AdaptiveEvaluationScheduler.java:38-40`), but `unavailable()` returns normally and the window is removed (`132-134`). | Either throw on ML failure to trigger retry, or change documentation to state conservative KEEP is the retry policy. |
| 5 | `AdaptiveDecisionEngine` | VERIFIED | `AdaptiveDecisionEngine.java:58-219`; 40 engine-related unit tests passed | Engine is synchronized and CAS-protected; sequence dedupe at `79-84`. | No functional change required. |
| 5 | `AdaptiveLimitAdvisor` | VERIFIED | `AdaptiveLimitAdvisor.java:49-79`; `AdaptiveLimitAdvisorTest.java` (6 methods) | Cooldown skip returns before engine (`59-65`); scheduler still removes the window, but `lastProcessedWindowSequence` is only advanced inside the engine (`206-219`). | Advance shared sequence on skip or document that higher sequences supersede skipped windows. |
| 5 | `AdaptiveEvaluationScheduler` | VERIFIED | `AdaptiveEvaluationScheduler.java:44-181`; scheduler/lock tests passed | Single-flight guard skips overlapping evaluations; leader lock is used only in Redis mode (`RateLimitStoreConfiguration.java:64-70`). | No functional change required beyond items above. |
| 5 | Anomaly assessment integration | PARTIALLY_IMPLEMENTED | Scheduler → provider → mapper → client → FastAPI trace at `AdaptiveEvaluationScheduler.java:148-163`, `HttpAnomalyAssessmentProvider.java:41-53`, `MetricsToFeaturesMapper.java:19-65`, `AnomalyServiceClient.java:29-40`, `main.py:116-136` | No automated live Java ↔ real Python test; failure/retry semantics inconsistent. | Add live wire test and fix retry documentation/behaviour. |
| 5 | Bounded limit calculation | VERIFIED | `AdaptiveDecisionEngine.java:180-241,309-332`; tests cover min/max/step/fraction | Decrease is `max(1, min(step, floor(limit × fraction)))` (`238-241`). | No change required. |
| 5 | Redis persistence of adaptive state | VERIFIED | `RedisAdaptiveLimitStore.java:29-54,77-119`; `RedisAdaptiveCoordinationIntegrationTest.java` (4 methods) | State survives limiter restarts; no TTL. | Document lifecycle and exclude from `SCAN`/delete safety issues. |
| 5 | New limit applied to subsequent requests | VERIFIED | `DynamicRateLimiter.java:65-80` reads store on every request; `AdaptiveMlIntegrationTest.java:135-138`; `AdaptiveEnabledIntegrationTest.java:104-114` | Limit is global, not per-client (`README.md:481`). | Accept or implement per-client limits later. |
| 5 | Default adaptive activation | PARTIALLY_IMPLEMENTED | `application.yml:22,70-73`; `RateLimitConfiguration.java:24-42` | Default deployment uses `store=memory` and `adaptive.enabled=false`; Redis/adaptive are opt-in. | Set explicit production profile flags for the intended live demo. |
| 6 | React application startup/build | VERIFIED | `frontend/package.json:6-13`; `frontend/dist/index.html`; production build recorded passed (`VERIFICATION.md:112,229`) | `npm run preview` has no API/ML proxy. | Add production routing (reverse proxy or runtime API URL). |
| 6 | Dashboard components and routes | VERIFIED | `App.tsx:12-27`; six routes; `VERIFICATION.md:117-126` records live browser route checks | Route assertions were DOM/API checks, not pixel-level visual review. | Optional screenshot review later. |
| 6 | Backend API integration | VERIFIED | `frontend/src/api/client.ts:197-212`; `useDashboardData.tsx:49-98` | Uses real endpoints; no runtime mock data in app code. | No change required. |
| 6 | Real vs mock data | VERIFIED | `client.ts:135-195,197-212`; fixtures only under `frontend/src/test/fixtures.ts` | Historical outage/dataset tests were CDP-intercepted simulations (`VERIFICATION.md:128-138`), not backend lifecycle tests. | Add real backend restart test if required. |
| 6 | Traffic monitoring visualisation | VERIFIED | `TrafficPage.tsx`; Recharts normalization in `dashboardHistory.ts`; `VERIFICATION.md:107-124,130-134` | Subnormal EWMA crash was fixed and regression-tested. | No change required. |
| 6 | Anomaly status | VERIFIED | `AnomaliesPage.tsx`; history mapping in `dashboardHistory.ts`; browser evidence `VERIFICATION.md:121` | Data is backend history, not direct ML stream. | No change required. |
| 6 | Adaptive decision history | VERIFIED | `DecisionsPage.tsx`; `DashboardHistoryService.java`; `AdaptiveEvaluationScheduler.java:169-180`; browser evidence `VERIFICATION.md:121` | History is bounded in memory and resets on backend restart (`application.yml:58-61`). | Persist history if restart continuity is required. |
| 6 | Static and adaptive modes | VERIFIED | `RateLimitingPage.tsx`; browser tab checks `VERIFICATION.md:122-124`; `Application.yml:70-73` | Both views are present; actual adaptive behaviour requires opt-in flag. | Enable adaptive in production profile. |
| 6 | Frontend production runtime config | NOT_IMPLEMENTED | `vite.config.ts:18-30` proxies only under `server`; `client.ts:15-16` uses build-time `import.meta.env`; `.env.example:1-8` | Built `dist` has empty API base and `/ml/health`; no production server/proxy serves `/api` or `/ml`. | Deploy behind a reverse proxy with same-origin `/api` and `/ml`, or rebuild with correct `VITE_API_BASE_URL` and provide CORS. |
| Evaluation | Framework implementation | IMPLEMENTED_NOT_VERIFIED | `evaluation/runner.py:233-339,342-372`; 37 evaluation tests collected with empty `lastfailed` | Harness requires prebuilt jar and starts loopback services only. | Run fresh current-HEAD evaluation after production wiring. |
| Evaluation | Current-HEAD live run | NOT_IMPLEMENTED | `evaluation/profile-freeze.json:2-21`; `evaluation/results/p0-frozen-profile/` contains only freeze and traces; no current manifest/raw results/logs | Historical manifests are tied to old commit `d7c3...` (`VERIFICATION.md:187-193`) and `phase7-repeated` was `--report-only` (`VERIFICATION.md:197-201`). | Run fresh non-`--report-only` evaluation into a new output directory. |
| Testing | Java suite | VERIFIED | 42 `TEST-*.xml` files in `target/surefire-reports`; aggregate line 2 of each report = 236 tests, 0 failures, 0 errors, 0 skipped; run marker `20261120222525` in report properties | Saved reports, not a fresh audit run. | Preserve reports and rerun after any fix. |
| Testing | Redis-dependent Java tests | VERIFIED | 17 methods in 4 classes: `RedisCounterStoreIntegrationTest` (6), `RedisRateLimiterMultiInstanceIntegrationTest` (2), `RedisAdaptiveCoordinationIntegrationTest` (4), `RedisAdaptiveEvaluationLockIntegrationTest` (5); all 0 skipped in saved XML | Environment-gated by `RedisTestServer.java:44-47,64-97,149-165`; they skip without Docker/external Redis. | Record Redis availability with every future run. |
| Testing | Integration tests | VERIFIED | 7 `@SpringBootTest` files / 24 methods: `web/*IntegrationTest`, `RateLimitingHttpTest`, `DashboardHistoryIntegrationTest` | No full stack including real Python and Redis in one test. | Add one controlled full-stack smoke test. |
| Testing | End-to-end tests | PARTIALLY_IMPLEMENTED | `AdaptiveBehaviorEndToEndTest.java` (5 methods) is in-process; `evaluation/runner.py` can launch real backend + ML | No current automated E2E with React + Spring + FastAPI + Redis; no current live evaluation result. | Execute the evaluation harness after deployment wiring. |
| Testing | Python ML suite | VERIFIED | 48 test functions / 76 parametrized cases; `VERIFICATION.md:22` records 76 passed; `ml-service/.pytest_cache/v/cache/lastfailed` is `{}` | Cache has 77 nodeids, including one stale nodeid; cache alone is not current proof. | Rerun from clean state in next phase. |
| Testing | Frontend suite | VERIFIED | 46 declared `it()` tests across 9 files; `frontend/node_modules/.vite/vitest/results.json:1` records 9 files with `failed=false`; typecheck/build passed (`VERIFICATION.md:111-112,229`) | Saved result file stores file-level status only, not raw per-test output; docs still say 23/43 tests. | Rerun and record exact pass count in next phase. |
| Testing | Evaluation framework suite | VERIFIED | 37 collected nodeids in `.pytest_cache/v/cache/nodeids`; `lastfailed={}`; `VERIFICATION.md:26` records 37 passed | No raw current-run log retained. | Rerun with fresh output. |
| Deployment | Spring production configuration | PARTIALLY_IMPLEMENTED | `application.yml:1-90`; no `application-prod.yml`; `pom.xml` has no Actuator | Port 8080 and ML URL are hardcoded; defaults are memory/static; no external secret store. | Add a production profile with env placeholders and explicit flags. |
| Deployment | Python service configuration | PARTIALLY_IMPLEMENTED | `ml-service/app/config.py:16-24,97-112`; `main.py:146-155` | `ML_HOST/ML_PORT` apply only to `python -m app.main`; documented Uvicorn commands bind `127.0.0.1` and no `--host 0.0.0.0` production command exists. | Add production command/container env and bind only behind a trusted network/proxy. |
| Deployment | Environment variables | PARTIALLY_IMPLEMENTED | `application.yml:11-12`; `config.py:17-24`; `client.ts:15-16`; `.env.example:1-8` | Redis host/port are runtime env; frontend `VITE_*` are build-time; backend port/ML URL/API keys have no documented env names. | Standardize runtime env vars for all services; build frontend per target or use runtime config. |
| Deployment | Hardcoded credentials/secrets | VERIFIED | `application.yml:46` has empty `api-keys: {}`; no `.env` or real secret in tracked files; test-only dummy keys exist in tests | API keys are plaintext config with no env placeholder; production has no API-key provisioning. | Inject hashed/secret-backed keys via environment/secret manager; remove demo allowlist. |
| Deployment | CORS | NOT_IMPLEMENTED | Repository-wide search found no `CorsConfiguration`, `@CrossOrigin`, or `WebMvcConfigurer`; `.env.example:1-4` recommends a public backend origin; `client.ts:150-158` sends `X-Client-Id` | Cross-origin browser deployment will fail preflight when `VITE_API_BASE_URL` is set. | Configure explicit allowed origins/headers or deploy same-origin behind reverse proxy. |
| Deployment | Dockerfile / compose | NOT_IMPLEMENTED | No `Dockerfile*`, `docker-compose*`, or compose file exists; `README.md:380-381,483-484,497-498` | No repeatable local/production multi-service deployment. | Add Dockerfiles and compose with Redis, backend, ML, and frontend/proxy. |
| Deployment | Kubernetes/CI/CD/process manager | NOT_IMPLEMENTED | No manifests, `.github/workflows`, systemd, supervisor, PM2, or scripts found | No automated build/test/deploy or restart policy. | Add CI and a process manager/orchestrator. |
| Deployment | Reverse proxy and TLS | NOT_IMPLEMENTED | Only Vite dev proxy exists (`vite.config.ts:18-30`); no nginx/Caddy/Traefik/TLS config | Static `dist` cannot serve `/api`/`/ml`; no HTTPS termination. | Add reverse proxy with TLS and same-origin routing. |
| Deployment | Health-check endpoints | PARTIALLY_IMPLEMENTED | `/api/health` (`HealthController.java:16-23`), `/api/system-status` (`SystemStatusController.java:11-24`), ML `/health` (`main.py:105-113`); no Actuator or readiness/liveness | Backend health is static; Redis health is throttled PING (`SystemStatusService.java:92-121`); ML calls are synchronous on every status request (`134-187`). | Add Actuator or explicit `/readyz` and `/livez`; orchestrator probes; cache ML status. |
| Deployment | Logging and error handling | PARTIALLY_IMPLEMENTED | SLF4J used in selected Java classes; no logging config; FastAPI `logging.basicConfig` (`main.py:46`); typed frontend errors (`client.ts:25-73`) | No rotation/JSON format/correlation IDs; no `@ControllerAdvice`; custom filter JSON only. | Add logging config and uniform error contract. |
| Deployment | Service-to-service communication | PARTIALLY_IMPLEMENTED | Java → ML: `AnomalyServiceClient.java:21-74`; ML URL `application.yml:65-68`; frontend → backend/ML `client.ts:197-212` | Hardcoded localhost/loopback; no auth, TLS, retry, circuit breaker, or service discovery. | Make URLs env-driven and deploy services on a private network behind proxy. |
| Deployment | Redis production setup | NOT_IMPLEMENTED | Only client config exists (`application.yml:9-14,47-51`); no Redis server deployment, persistence, backup, auth/TLS, pool, cluster/sentinel config | `failure-mode: open` degrades to per-instance counters during outage. | Provision Redis and document failure mode, persistence, and key-prefix isolation. |
| Deployment | Production startup commands | NOT_IMPLEMENTED | Docs use dev commands: `README.md:550-620`, `ml-service/README.md:112-126`; only evaluator builds loopback `java -jar` command (`runner.py:233-262`) | No documented production backend jar command, Uvicorn bind command, or static frontend serve command. | Add exact production startup commands to deployment scripts (not necessarily README). |
| Deployment | Persistence | PARTIALLY_IMPLEMENTED | Adaptive Redis state persists; counter keys have TTL; dashboard history is in-memory (`application.yml:58-61`); ML model retrains each start (`main.py:43-54`) | No durable dashboard history or stable model artifact. | Decide which state must survive restarts and persist it. |

## Test status (artifact-backed, not freshly executed in this audit)

| Suite | Total declared/collected | Passed | Failed | Errors | Skipped | Notes |
|---|---:|---:|---:|---:|---:|---|
| Java | 236 | 236 | 0 | 0 | 0 | 42 saved `TEST-*.xml` files; aggregate of `tests/failures/errors/skipped` attributes on line 2 of each file. Redis-enabled run. |
| Python ML | 76 | 76 | 0 | 0 | 0 | `VERIFICATION.md:22`; `lastfailed={}`; cache has one stale nodeid, so source count is authoritative. |
| Frontend | 46 | 46 | 0 | 0 | 0 | 9 files with `failed=false` in `frontend/node_modules/.vite/vitest/results.json:1`; 46 declared tests in current source. Raw per-test log absent. |
| Evaluation framework | 37 | 37 | 0 | 0 | 0 | 37 nodeids and `lastfailed={}`; `VERIFICATION.md:26`. |
| **Combined** | **395** | **395** | **0** | **0** | **0** | No fresh audit run was performed; these are saved-artifact results for the current or near-current tree. |

Additional test facts:

- Redis-dependent tests: **17 methods in 4 classes**, all passed with 0 skips in the saved Java run. They are environment-gated and would skip without Docker or an external Redis (`RedisTestServer.java:44-47,64-97,149-165`).
- Integration tests: **24 methods in 7 `@SpringBootTest` classes** (21 web + 3 dashboard history).
- End-to-end-style tests: `AdaptiveBehaviorEndToEndTest.java` has 5 in-process methods; `AdaptiveMlIntegrationTest.java` has 3 methods using an HTTP stub; the evaluation harness can launch real services but has **no current-HEAD live result**.
- Unit-test success is **not** complete system verification: no automated test covers React + Spring Boot + real FastAPI + Redis together, and no current live comparative evaluation exists.

## Actual end-to-end flow traces

### Flow A — API request path

1. `RateLimitFilter.shouldNotFilter` selects `/api/**` and skips excluded paths: `RateLimitFilter.java:61-71`, `application.yml:25-32`.
2. Every non-`/api/metrics` request increments `TrafficMetrics.recordRequest()`: `RateLimitFilter.java:77-82`.
3. Identity is checked before the limiter: untrusted IDs receive 401 and `otherError` is recorded (`84-90,141-152`). Trust decision logic is in `ClientIdentityValidator.java:26-43`.
4. Client key is resolved from `X-Client-Id`, with sanitization/remote-address fallback and hashed storage form: `RateLimitFilter.java:191-194`, `ClientKey.java:17-57`.
5. `RateLimiter.tryAcquire(key)` runs either `StaticRateLimiter.java:49-61` (default) or `DynamicRateLimiter.java:65-80` (adaptive mode).
6. Redis mode increments a fixed-window key with one Lua `INCR`/`PEXPIRE` script and applies fail-open/fail-closed fallback: `RedisCounterStore.java:30-39,67-86`.
7. The filter writes limit headers and maps denial to 429 or degraded fail-closed to 503: `RateLimitFilter.java:94-114,154-189`.
8. Allowed/rejected/error outcomes are recorded in `TrafficMetrics`: `RateLimitFilter.java:100-138`.

**Flow A conclusion:** implemented and test-covered. Main integration caveats are the security-sensitive default identity allowlist, non-atomic dynamic limit read/increment, degraded fail-open rejection metric semantics, and the absence of an HTTP-level Redis outage test.

### Flow B — Adaptive control loop

1. `MonitoringService.updateObservations()` runs at `monitoring.observation-interval` (default 30 s): `MonitoringService.java:72-99`, `application.yml:54-56`.
2. `TrafficMetrics.closeWindow()` captures counts/rate, measures actual elapsed window length, and increments sequence last: `TrafficMetrics.java:61-100`.
3. `EwmaCalculator.update()` smooths the completed rate; snapshot and EWMA are published under a write lock: `MonitoringService.java:80-94`, `EwmaCalculator.java:17-31`.
4. `CompletedWindowStore.publish()` queues the snapshot (max 64); listeners are notified after unlocking: `CompletedWindowStore.java:41-51`, `MonitoringService.java:95-109`.
5. `AdaptiveEvaluationScheduler.onWindowPublished()` calls `evaluate()`; windows are consumed in ascending sequence with single-flight, leader lock, renew, validity check, and removal only after normal return: `AdaptiveEvaluationScheduler.java:86-146`.
6. `TrafficAssessment` is built from current rate, EWMA, error rates, counts, sequence, and duration: `AdaptiveEvaluationScheduler.java:148-159`.
7. `MetricsToFeaturesMapper.toRequest()` derives four ML features: `MetricsToFeaturesMapper.java:19-65`.
8. `HttpAnomalyAssessmentProvider` calls `AnomalyServiceClient.detect()` → `POST /detect`: `HttpAnomalyAssessmentProvider.java:38-65`, `AnomalyServiceClient.java:29-41`.
9. FastAPI validates the payload and calls Isolation Forest `predict()`: `main.py:116-136`, `schemas.py:19-70`, `detector.py:328-375`.
10. The provider converts success/failure into `AnomalyAssessment`; failures become `unavailable()` without throwing (`HttpAnomalyAssessmentProvider.java:46-64`).
11. `AdaptiveLimitAdvisor.evaluateAndApply()` applies cooldown then calls the engine: `AdaptiveLimitAdvisor.java:49-79`.
12. `AdaptiveDecisionEngine.evaluate()` applies idle/unavailable/anomaly/error/spike/growth/recovery rules, bounded decreases/increases, and CAS-persists state with sequence/fence: `AdaptiveDecisionEngine.java:58-219,238-241,309-332`.
13. `DynamicRateLimiter.tryAcquire()` reads the shared limit on every subsequent request, so the new limit affects the next request: `DynamicRateLimiter.java:65-80`.

**Flow B conclusion:** source-complete and unit/integration-test-covered with HTTP stubs. Main gaps are no real Java↔FastAPI automated test, ML failure/retry semantics mismatch, synchronous ML call in the monitoring listener, cooldown sequence acknowledgement, bounded window buffer dropping, and no current live evaluation result.

## Prioritised findings

### 1. CRITICAL — must fix before correct live deployment

1. **Production frontend cannot reach backend/ML as shipped.** Proxies exist only in the Vite dev server; `VITE_API_BASE_URL` is empty and build-time; built `dist` has no production router. Evidence: `vite.config.ts:18-30`, `client.ts:15-16`, `.env.example:1-8`, `package.json:6-13`.
2. **Backend-to-ML URL is hardcoded to localhost/loopback.** Evidence: `application.yml:65-68`, `MlServiceProperties.java:13`, `config.py:60-61,101-102`, `README.md:576-592`. A separately deployed FastAPI service will be unreachable.
3. **Cross-origin browser access is not configured.** Evidence: no CORS configuration in source; `.env.example:1-4` suggests a public backend origin; `client.ts:150-158` sends a custom header requiring preflight.
4. **The default deployment is static/in-memory, not the advertised adaptive/Redis system.** Evidence: `application.yml:22,70-73`, `RateLimitStoreConfiguration.java:31-70`, `RateLimitConfiguration.java:24-42`. Production flags must be explicit.
5. **No container/orchestration/reverse-proxy/startup path exists for a live deployment.** Evidence: no Dockerfile/compose/Kubernetes/systemd/nginx/CI files; `README.md:380-381,483-484,497-498`.

No critical algorithmic defect was found that breaks Flow A or Flow B in the supported local configuration; the critical items above are deployment-integration defects.

### 2. IMPORTANT — required for reliable integration and deployment

- Fix ML failure semantics/retry documentation (`HttpAnomalyAssessmentProvider.java:54-64`, `AdaptiveEvaluationScheduler.java:38-40,132-134`).
- Advance or document skipped window sequences during cooldown (`AdaptiveLimitAdvisor.java:59-65`, `AdaptiveDecisionEngine.java:206-219`).
- Make `AdaptiveDecisionEngine.reset()` fenced or admin-only (`AdaptiveDecisionEngine.java:346-351`).
- Separate degraded fail-open rejections from normal 429 metrics (`RateLimitFilter.java:100-107`).
- Resolve duplicate `Clock` beans explicitly (`RateLimitConfiguration.java:19-22`, `MonitoringConfig.java:11-14`).
- Add production Redis auth/TLS/pool/persistence/backup configuration and a dedicated Redis health signal (`application.yml:9-14,47-51`, `README.md:485`).
- Replace default header-only test client IDs and plaintext API-key config with environment/secret-backed production identity (`application.yml:35-46`, `ClientIdentityValidator.java:26-43`).
- Add readiness/liveness endpoints and healthcheck orchestration (`HealthController.java:16-23`; no Actuator).
- Add centralized logging, rotation, correlation IDs, and a uniform error contract.
- Add a real Java ↔ FastAPI smoke test and a fresh current-HEAD evaluation run.
- Decide whether a persisted ML artifact is required; current service trains synthetic data on every start (`main.py:43-54`, `detector.py:235-298`).
- Move synchronous ML evaluation off the monitoring tick or provide backpressure visibility (`MonitoringService.java:95-109`, `AdaptiveEvaluationScheduler.java:161`, `CompletedWindowStore.java:23,45-49`).

### 3. OPTIONAL — can be completed later

- Replace Redis `KEYS` reset with `SCAN` (`RedisCounterStore.java:90-101`).
- Implement explicit trend abstraction instead of current/EWMA ratio.
- Persist dashboard history beyond process restarts (`application.yml:58-61`).
- Implement per-client adaptive limits instead of one global limit (`README.md:481`).
- Improve visual screenshot review and real backend restart tests (`VERIFICATION.md:150-156`).
- Correct stale docs: Vite proxy `500` vs implemented `503`, and in-memory eviction wording (`README.md:488-489`; `proxyError.ts:3-29`; `InMemoryCounterStore.java:12-50`).
- Add cluster-wide traffic metric aggregation for multi-instance accuracy (`README.md:486`).

## Final assessment

### 1. Overall project completion assessment

The software implementation is substantially complete as a **local prototype**: all six functional phases have source implementations, saved Java tests currently report 236/236 passing with 0 skips, saved Python/frontend/evaluation results report all tests passing, and historical live evidence covers two-instance Redis behaviour and browser dashboard checks. The adaptive control loop is source-traceable from monitoring windows through FastAPI to Redis-backed limit updates and subsequent request enforcement.

It is **not deployment-ready**. The remaining work is integration/configuration/evidence work, not wholesale feature development. The main risk is that the shipped defaults and dev-only routing do not form a deployable production system, and no current-HEAD full-stack live evaluation exists.

### 2. Exact list of critical bugs

1. Built React frontend has no production path to `/api` or `/ml` (`vite.config.ts:18-30`, `client.ts:15-16`, `package.json:8`).
2. Spring Boot ML base URL is hardcoded to `http://localhost:8000` with a Java default of `http://127.0.0.1:8000` (`application.yml:65-68`, `MlServiceProperties.java:13`).
3. FastAPI default bind and documented commands are loopback-only (`config.py:60-61,101-102`, `ml-service/README.md:112-126`).
4. No CORS configuration exists for the documented cross-origin frontend option (`.env.example:1-4`, `client.ts:150-158`).
5. Production defaults use memory/static mode and disable adaptive behaviour (`application.yml:22,70-73`).
6. No production deployment artifacts or commands exist to run the four services together.

### 3. Exact list of missing integrations

1. Automated live Java → real Python FastAPI integration test.
2. Current-HEAD live evaluation run with manifest, raw results, logs, and report.
3. Persisted Isolation Forest model loading (currently synthetic training at startup).
4. Production frontend routing: reverse proxy/same-origin `/api` and `/ml`, or runtime API configuration plus CORS.
5. Production backend↔ML and browser↔backend URL configuration via runtime environment variables.
6. Redis production deployment with auth/TLS/persistence/backup and dedicated health reporting.
7. Containerization/orchestration (Dockerfile, compose, process manager/Kubernetes) and CI/CD.
8. Readiness/liveness probes wired into an orchestrator.
9. Cluster-wide metric aggregation for multi-instance adaptive decisions.
10. Durable dashboard history and stable model artifact lifecycle.

### 4. Deployment blockers

- No Dockerfile, docker-compose, Kubernetes, systemd/supervisor/PM2, nginx/Caddy/Traefik, TLS config, or CI/CD.
- Frontend production build cannot resolve backend/ML endpoints.
- No CORS for cross-origin frontend deployment.
- Hardcoded localhost/loopback service URLs.
- No production Spring profile; memory/static defaults; adaptive and Redis opt-in.
- No production Redis server, auth/TLS, persistence, pool, cluster/sentinel, or backup configuration.
- Health endpoint is static `UP`; no Actuator/readiness/liveness or orchestrator probes.
- No documented production startup commands for backend, ML service, frontend static server, or Redis.
- No centralized logging, correlation IDs, or production error contract.
- No fresh current-HEAD full-stack/evaluation evidence.
- Default identity allowlist and empty API-key map are unsafe for production.

### 5. Recommended order of implementation

1. **Preserve and freeze current work**: do not refactor algorithms; record HEAD, dirty-file list, and test artifact hashes.
2. **Production configuration pass**: env-driven backend port, Redis host/port/auth/TLS, ML URL, adaptive/redis flags; remove demo identity allowlist from production config.
3. **Fix integration defects**: CORS or same-origin proxy; ML retry/docs consistency; degraded metric classification; fenced reset; duplicate `Clock` bean.
4. **Frontend production routing**: serve `dist` behind a reverse proxy that maps `/api` and `/ml`, or implement runtime API base configuration.
5. **Containerize**: Dockerfiles for Spring Boot jar, FastAPI, frontend/proxy, and Redis; one compose file with healthchecks, restart policies, named volumes, and explicit env vars.
6. **Add health and observability**: `/livez` and `/readyz` (or Actuator), Redis/ML readiness, structured logging, correlation IDs, uniform error body.
7. **Verify integration**: run one real Java → FastAPI test, one HTTP Redis-outage test, and one full-stack smoke test through the frontend/proxy.
8. **Run fresh evaluation**: use `evaluation/profile-freeze.json`, a new output directory, non-`--report-only` mode, aligned 30 s intervals, and record commit/tool versions.
9. **Optional hardening only after deployment works**: persisted ML model, per-client adaptive limits, durable history, cluster-wide metrics.

### 6. Next specific phase to execute

**Phase 6A — Production Wiring and Deployment Rehearsal.**

Deliver exactly these items before touching algorithms:

1. Add a production Spring profile with environment-driven `server.port`, `ml-service.base-url`, `rate-limit.store`, `adaptive.enabled`, Redis connection/auth/TLS, and API-key configuration.
2. Add a reverse-proxy configuration that serves `frontend/dist` and routes same-origin `/api` and `/ml`; alternatively configure runtime frontend API URLs plus CORS.
3. Add Dockerfile(s), one `docker-compose.yml`, healthchecks, and explicit production startup commands for Redis, backend, ML service, and frontend/proxy.
4. Run a live smoke test: frontend page → `/api/demo` → 200/429 headers → `/api/metrics` → `/api/adaptive/status` → ML `/health` → Redis-backed shared counter/limit.
5. Re-run all suites and save a new current-HEAD evaluation manifest under a new output directory.
