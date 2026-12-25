# AI-Driven Adaptive API Rate Limiter

**Final Year Project | B.Tech Computer Science and Engineering | Academic Session 2026–2027**

An adaptive API rate-limiting prototype that combines request enforcement, traffic monitoring, EWMA-based trend analysis, machine-learning-based anomaly assessment, and bounded adaptive limit decisions.

The project studies the trade-off between protecting API availability and avoiding unnecessary rejection of legitimate traffic. It is an implementation and evaluation project; it does not claim to invent rate limiting, EWMA, or Isolation Forest.

This README reflects the implementation and verification evidence available at the time of its latest update. Test counts are tied to their specific verification runs and must not be combined into a single claim.

---

## 1. Project Overview

Conventional API rate limiters enforce a predefined request quota within a time window. Fixed limits protect services from excessive traffic, but they do not automatically respond to changing traffic conditions.

This project integrates:

- **Java 17 and Spring Boot** for API request handling and rate-limit enforcement.
- **Fixed-window rate limiting** for the baseline request-control mechanism.
- **Traffic monitoring and EWMA** for observing and smoothing request-rate trends.
- **Python FastAPI** for exposing the machine-learning assessment service.
- **Isolation Forest** for identifying potentially unusual traffic patterns.
- **An adaptive decision engine** for making bounded runtime limit decisions.
- **A dynamic rate limiter** for applying updated limits to subsequent requests.
- **React + TypeScript + Vite** for the monitoring dashboard.
- **Redis** for shared counters, shared adaptive-limit state and leader coordination.

The current implementation has both in-memory and Redis-backed capabilities. They are verified under different conditions and are not interchangeable deployment modes.

## 2. Research Focus and Scope

### Research Question

Can traffic trend analysis and machine-learning-based anomaly assessment, combined with bounded adaptive rate-limit decisions, provide a useful alternative to conventional fixed-window rate limiting under controlled API traffic scenarios?

### Project Scope

The project focuses on integrating and evaluating:

1. API rate-limit enforcement.
2. EWMA-based traffic trend analysis.
3. Isolation Forest anomaly assessment.
4. Bounded adaptive decisions.
5. Static-versus-adaptive behaviour under controlled traffic scenarios.

The project also examines false positives, legitimate-request rejection, recovery behaviour, global adaptation and storage behaviour.

## 3. System Architecture and Execution Model

### 3.1 Component Flow

```mermaid
flowchart LR
    ApiClient --> SpringBoot[Spring Boot Backend]
    ApiClient -->|/gateway/{id}/**| Gateway[API Gateway Filter]
    Gateway --> Upstreams[Registered Upstream APIs]
    Gateway --> Monitor
    SpringBoot --> MemoryStore[Memory Counter Store]
    SpringBoot --> Redis[(Redis)]
    SpringBoot --> Monitor[Traffic Monitoring + EWMA]
    Monitor --> Engine[Adaptive Decision Engine]
    Engine --> MlService[Python FastAPI ML Service]
    MlService --> IF[Isolation Forest]
    IF --> Engine
    Engine --> Redis
    Engine --> SpringBoot
    SpringBoot --> Dashboard[React Dashboard]
    Dashboard --> SpringBoot
    Dashboard --> MlService
```

### 3.2 Request and Adaptation Flow

```mermaid
sequenceDiagram
    participant C as API Client
    participant F as RateLimitFilter
    participant M as Traffic Monitoring
    participant A as Adaptive Engine
    participant ML as ML Service
    participant R as Redis

    C->>F: HTTP request with X-Client-Id
    F->>R: Atomic counter check when Redis mode is enabled
    F->>M: Record request/allowed/rejected outcome
    M->>M: Close window and update EWMA
    A->>M: Read current monitoring snapshot
    A->>ML: Request anomaly assessment
    ML-->>A: Anomaly score and prediction
    A->>R: Publish shared adaptive limit when Redis mode is enabled
    F-->>C: Response with rate-limit headers or HTTP 429
```

### 3.3 Dashboard Flow

The React dashboard is a presentation and monitoring layer. It consumes backend REST APIs and displays the state reported by the backend.

It does not independently calculate backend EWMA values, perform the Isolation Forest assessment, or enforce request limits.

### 3.4 Important Execution Detail

Request filtering is performed on the request path. Monitoring and adaptive evaluation run separately through the monitoring/scheduling workflow.

A newly applied limit affects subsequent requests; it does not retroactively change a request that has already been processed.

### 3.5 Gateway Request Flow

```mermaid
sequenceDiagram
    participant C as API Client
    participant G as ApiGatewayFilter
    participant L as TargetRateLimiter
    participant U as Upstream API
    participant M as Traffic Monitoring

    C->>G: /gateway/{targetId}/** + X-Client-Id + X-API-Key
    G->>G: Validate client and resolve target
    G->>L: tryAcquire(targetId, client, target limit)
    alt limit exceeded
        G->>M: Record rejected
        G-->>C: HTTP 429 + rate-limit headers (upstream not called)
    else allowed
        G->>U: Forward method, path, headers and body
        U-->>G: Status, headers and body
        G->>M: Record request/allowed/error outcome
        G-->>C: Upstream response + gateway headers
    end
```

The gateway never retries a request automatically. A `429` returned by the upstream is relayed separately from a gateway `429` and is distinguished with the `X-Gateway-Error` header.

## 4. Technology Stack

| Layer | Technology |
|---|---|
| Backend | Java 17, Spring Boot 3.5.x |
| Build Tool | Maven |
| Baseline Rate Limiter | Fixed-window rate limiter |
| Adaptive Enforcement | Adaptive decision engine and dynamic rate limiter |
| Traffic Monitoring | Spring Boot monitoring components |
| Trend Analysis | Exponentially Weighted Moving Average (EWMA) |
| ML Service | Python, FastAPI, Pydantic |
| Anomaly Detection | Isolation Forest |
| Shared State / Coordination | Redis |
| Frontend | React, TypeScript, Vite |
| Backend Testing | JUnit, Spring Boot Test |
| ML Testing | pytest |
| Frontend Testing | Vitest, TypeScript typecheck, production build |

## 5. How the System Works

1. An API client sends a request to the Spring Boot application.
2. The rate-limit filter identifies the client and checks the active limit and counter.
3. An allowed request proceeds to the API endpoint. A rejected request receives HTTP `429 Too Many Requests`.
4. Request outcomes and traffic metrics are recorded.
5. Monitoring windows and EWMA provide traffic-trend information.
6. The Java feature mapper prepares traffic features for the ML service.
7. Spring Boot communicates with the Python FastAPI service.
8. Isolation Forest returns an anomaly assessment.
9. The adaptive decision engine evaluates the available trend and anomaly information using decision rules and configured bounds.
10. The adaptive limit advisor proposes a new limit, and the dynamic limiter applies it for subsequent requests.
11. The dashboard reads backend-reported metrics, history, decisions and system status.

**Important:** An anomaly assessment does not automatically mean that traffic is malicious. A legitimate traffic surge can also look unusual to an anomaly-detection model.

## 6. Components Implemented

### 6.1 Spring Boot Backend

- Static fixed-window request limiting with configurable limit and observation window.
- Client identification and request counting.
- HTTP `429` responses when the quota is exhausted.
- Rate-limit response headers: `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset` and `Retry-After`.
- Dynamic limit application for subsequent requests.
- Adaptive engine, advisor, properties and scheduled evaluation.
- Per-window request counts, current/average request rates, error rate and EWMA.
- Bounded, durable traffic, anomaly, decision and limit history exposed through `/api/history`.
- Runtime system status through `/api/system-status`.
- Atomic Redis counters with Lua scripts, shared current-limit storage and a Redis leader lock.
- Configurable minimum/maximum adaptive limits, cooldown and confirmation windows.
- Public API gateway at `/gateway/{targetId}/**` with client authentication, client-scoped target limits, real outbound forwarding and response relay.
- SSRF protection on every outbound hop, redirect re-validation, response-size caps, timeouts and hop-by-hop/credential header stripping.

### 6.2 Python ML Service

- Python FastAPI service on port `8000`.
- Request-schema validation.
- Isolation Forest anomaly assessment through `/detect`.
- Health and model metadata through `/health` and `/model/info`.
- Backend calls the ML service through `AnomalyServiceClient` and stores the latest assessment for the dashboard.
- ML availability and evaluation-status reporting through the backend.
- The current model is trained on synthetic data; real-world accuracy is not established.

### 6.3 React Monitoring Dashboard

The unified dashboard contains eight pages:

| Page | Main Information |
|---|---|
| Overview | Current limit, mode, request metrics, traffic chart and recent history |
| Rate Limiting | Static/adaptive views, request tester and limit timeline |
| Traffic Monitoring | Traffic metrics, request/EWMA trends and monitoring-window history |
| Anomaly Detection | Latest ML assessment, anomaly history, model information and feature values |
| Adaptive Decisions | Decision history, limit timeline and decision/anomaly co-occurrence |
| Target APIs | Saved upstream targets, outbound probes, paced runs and recommendations |
| API Gateway | Live gateway requests, client credentials, rate-limit headers and relayed responses |
| System Status | Backend/API connectivity, storage state, scheduler status, ML availability and effective configuration |

The dashboard also supports:

- Time-range filtering.
- CSV exports.
- Empty-history states.
- Stale-data messaging.
- Backend-unavailable states.

The frontend uses actual backend responses rather than fabricated history data.

### 6.4 Evaluation Harness

`evaluation/` contains a deterministic synthetic trace replay framework that compares static and adaptive modes, polls `/api/adaptive/status`, computes metrics and can generate CSV/JSON/SVG artifacts locally.

Generated evaluation artifacts may be produced locally and are not committed with the implementation.

## 7. Traffic Monitoring and EWMA

The monitoring layer records request, allowed, rejected and traffic metrics across bounded monitoring windows. EWMA smooths the observed request rate so that adaptive decisions react to trends rather than a single noisy sample.

The EWMA recurrence used for verification is:

\[
EWMA_t = \alpha X_t + (1-\alpha)EWMA_{t-1}
\]

Where:

- \(X_t\) = current observation.
- \(\alpha\) = smoothing factor.
- \(EWMA_{t-1}\) = previous EWMA value.

EWMA gives greater importance to recent observations while retaining information from previous observations.

Live verification checked `119` consecutive history pairs with α = `0.3`. The maximum recurrence error was approximately `1.11 × 10⁻¹⁶`.

## 8. Adaptive Decision Mechanism

The adaptive decision engine combines traffic information and anomaly assessment with bounded decision rules.

Supported decision outcomes are:

- `INCREASE_LIMIT`
- `DECREASE_LIMIT`
- `KEEP_LIMIT`

Traffic spikes or unusual conditions may result in a conservative reduction. Normal conditions can support recovery, subject to configured bounds and cooldown behaviour. The implementation includes confirmation windows and never treats an increasing EWMA trend alone as proof of an attack.

The live verification run recorded `120` decisions: `4 DECREASE_LIMIT` and `116 KEEP_LIMIT`, with an observed limit path of `5→4→3→2→1`.

A decision is not proof that a traffic pattern is malicious. Decision/anomaly co-occurrence in the dashboard represents correlation across retained records, not proven causation.

The current adaptive limit is global rather than independently maintained for every client. This is a known design limitation.

## 9. Machine-Learning Component

The Python service exposes an Isolation Forest model through FastAPI.

### Traffic Features

| Feature | Meaning |
|---|---|
| `request_rate` | `request_count / interval_seconds`; requests per second |
| `error_rate` | `error_count / request_count`; `0.0` when there are no requests |
| `burst_ratio` | `current_rate / baseline_rate`; clamped for a zero baseline |
| `request_count` | Raw request count observed during the interval |

Reported model defaults are `200` estimators, `2000` synthetic training samples, contamination `0.05` and random state `42`. These are configuration details, not a claim of real-world accuracy.

### ML Service Endpoints

| Method | Endpoint | Purpose |
|---|---|---|
| GET | `/health` | Check ML service health |
| GET | `/model/info` | Retrieve model metadata |
| POST | `/detect` | Perform anomaly assessment |
| GET | `/docs` | Interactive API documentation |
| GET | `/openapi.json` | OpenAPI schema |

The latest backend feature vector was submitted to the ML detection endpoint during verification, and the returned score matched the corresponding backend history assessment for that window. Normal and extreme direct test inputs produced different assessments, and invalid payloads were rejected.

## 10. Redis Integration and Shared State

Redis is opt-in. The default `rate-limit.store=memory` preserves single-instance behaviour and requires no Redis.

When `rate-limit.store=redis`:

- Request counters are shared across application instances and incremented atomically with a Lua script (`INCR` + `PEXPIRE` on first increment).
- The current adaptive limit is shared, so limit changes made by the leader are observed by all instances.
- Adaptive evaluation is guarded by a Redis leader lock (`SET NX PX`). Only the lock holder evaluates and updates the limit.
- Metrics used for adaptive decisions are still collected per instance. The leader evaluates its own local monitoring snapshot; there is no cluster-wide metric aggregation.

Default keys (prefix `rl`):

| Key | Purpose |
|---|---|
| `rl:fw:{windowStartEpochMillis}:{clientId}` | Fixed-window request counter |
| `rl:limit:current` | Shared adaptive limit |
| `rl:adaptive:lock` | Adaptive-evaluation leader lock |

Configuration snippet:

```yaml
spring:
  data:
    redis:
      host: ${REDIS_HOST:localhost}
      port: ${REDIS_PORT:6379}
      timeout: 500ms
      connect-timeout: 500ms

rate-limit:
  store: memory            # memory (default) or redis
  redis:
    key-prefix: rl
    ttl-grace: 30s
    failure-mode: open     # base default; docker-compose/prod use closed
    failure-log-interval-seconds: 30

adaptive:
  enabled: false
  evaluation-lock-ttl-seconds: 60

dashboard-history:
  max-records: 120          # per traffic/anomaly/decision/limit series; persisted in H2/Postgres
```

Failure behaviour:

- `failure-mode=open` (base local default): Redis outages fall back to local counters and the last known adaptive limit; distributed guarantees do not apply while degraded.
- `failure-mode=closed` (docker-compose and production default): requests are rejected while Redis is unavailable.
- If the leader lock is unavailable, adaptive evaluation is skipped for that cycle; request limiting continues normally.

**Important:** Dashboard history is bounded and persisted in the configured relational database (H2 file mode by default, Postgres when `DB_URL` points there). It survives browser refresh and backend restarts. It is not Redis-backed; Redis remains the optional shared counter/adaptive-state store.

## 11. API Endpoints

Check the current controller and DTO files for exact request and response fields. Do not assume undocumented endpoints or response schemas.

### Spring Boot Backend (`http://localhost:8080`)

| Method | Endpoint | Purpose |
|---|---|---|
| GET | `/api/health` | Backend health |
| GET | `/api/demo` | Demonstration endpoint used by the request tester |
| GET | `/api/metrics` | Traffic totals, rates, EWMA and window metrics |
| GET | `/api/adaptive/status` | Adaptive mode, current limit, anomaly assessment and decision counters |
| GET | `/api/system-status` | Backend, storage, monitoring, Redis and ML status |
| GET | `/api/history` | Bounded durable traffic, anomaly, decision and limit history |
| GET | `/api/apis` | List saved API targets |
| POST | `/api/apis` | Create an API target |
| GET | `/api/apis/{id}` | Read one saved API target |
| PUT | `/api/apis/{id}` | Update an API target |
| DELETE | `/api/apis/{id}` | Delete an API target and its saved traffic runs |
| POST | `/api/apis/{id}/test` | Send one outbound probe to a saved target |
| POST | `/api/apis/test` | Send one outbound probe without saving a target |
| POST | `/api/apis/{targetId}/runs` | Start a paced traffic run |
| GET | `/api/apis/{targetId}/runs` | List saved runs for a target |
| GET | `/api/apis/runs/{runId}` | Read one traffic run with samples |
| GET | `/api/apis/{targetId}/recommendation` | Read an advisory limit recommendation |
| POST | `/api/apis/{targetId}/recommendation/apply` | Explicitly apply the current recommendation |
| GET | `/api/gateway/status` | Gateway configuration summary |
| ANY | `/gateway/{targetId}/{path}` | Public gateway entry point; requires `X-Client-Id` and (when enabled) `X-API-Key` |

### Gateway headers

Gateway responses expose the following headers where applicable:

| Header | Meaning |
|---|---|
| `X-RateLimit-Limit` | Target limit used for this request |
| `X-RateLimit-Remaining` | Remaining requests in the current window |
| `X-RateLimit-Reset` | Window reset time (epoch seconds) |
| `X-RateLimit-Algorithm` | Limiter algorithm used for the target |
| `Retry-After` | Seconds to wait after a gateway or upstream `429` |
| `X-Gateway-Target-Id` | Resolved target identifier |
| `X-Gateway-Upstream-Status` | Upstream status code when a response was relayed |
| `X-Gateway-Latency-Ms` | Gateway-to-upstream latency in milliseconds |
| `X-Gateway-Error` | `gateway-rate-limited`, `upstream-rate-limited`, `upstream-unreachable` or `blocked-target` |

### Gateway configuration

| Property | Environment variable | Default | Purpose |
|---|---|---|---|
| `gateway.enabled` | `GATEWAY_ENABLED` | `true` | Enable the public gateway filter |
| `gateway.require-client-api-key` | `GATEWAY_REQUIRE_CLIENT_API_KEY` | `true` | Require `X-API-Key` for known clients |
| `gateway.max-request-body-bytes` | `GATEWAY_MAX_REQUEST_BODY_BYTES` | `1048576` | Reject oversized request bodies with `413` |
| `gateway.forward-client-headers` | `GATEWAY_FORWARD_CLIENT_HEADERS` | `true` | Forward safe caller headers upstream |

Client credentials reuse `rate-limit.client-identity.api-keys.<client-id>`. Gateway traffic is recorded in the same traffic metrics used by monitoring, EWMA and adaptive evaluation. Gateway target-limit state is held per backend process: run a single gateway replica, or use sticky routing, if cluster-wide per-client target quotas are required.

The target-API control plane (`/api/apis/**`, `/api/tests/**`) is protected by `app.management.api-key` in production. The React dashboard does not call these endpoints; use the key directly with an API client when administering targets. The backend refuses to start in the `prod` profile when management protection is disabled, `MANAGEMENT_API_KEY` is empty, gateway client API-key validation is disabled, or client identity validation is disabled. Do not use `SPRING_APPLICATION_JSON` to weaken these production safety flags.

Public gateway telemetry endpoints (`/api/gateway/telemetry`, `/api/gateway/requests`) return real aggregate and request data with client IDs, application names and raw error details redacted. Authenticated detailed views are available at `/api/gateway/telemetry/detailed` and `/api/gateway/requests/detailed` with `X-Management-Key`. Do not expose the detailed views to anonymous users.

### Python FastAPI Service (`http://localhost:8000`)

| Method | Endpoint | Purpose |
|---|---|---|
| GET | `/health` | ML service health |
| GET | `/model/info` | Model information |
| POST | `/detect` | Anomaly assessment |
| GET | `/docs` | Interactive API documentation |
| GET | `/openapi.json` | OpenAPI schema |

## 12. Project Directory Structure

```text
adaptive-rate-limiter/
├── src/
│   ├── main/
│   │   ├── java/com/example/ratelimiter/
│   │   │   ├── adaptive/           # Engine, advisor, provider and properties
│   │   │   ├── adaptive/client/    # ML service client and DTOs
│   │   │   ├── adaptive/integration/ # Scheduler and assessment mapping
│   │   │   ├── adaptive/lock/      # Leader-lock abstraction (Redis/no-op)
│   │   │   ├── adaptive/store/     # Shared adaptive-limit stores
│   │   │   ├── config/             # Configuration and properties
│   │   │   ├── controller/         # REST controllers
│   │   │   ├── gateway/            # Public API gateway filter and forwarder
│   │   │   ├── history/            # Bounded dashboard history
│   │   │   ├── monitoring/         # Metrics, EWMA and monitoring service
│   │   │   ├── observability/      # System-status aggregation
│   │   │   ├── ratelimit/          # Filter, limiters and decisions
│   │   │   ├── ratelimit/store/    # Counter stores (memory/Redis)
│   │   │   └── AdaptiveRateLimiterApplication.java
│   │   └── resources/application.yml
│   └── test/                       # Java tests
├── ml-service/                     # FastAPI ML service and tests
├── frontend/                       # React + TypeScript dashboard and tests
├── evaluation/                     # Evaluation harness and tests
├── pom.xml, mvnw, mvnw.cmd
├── VERIFICATION.md
└── README.md
```

## 13. Current Implementation Status

| Area | Current Status | Evidence / Qualification |
|---|---|---|
| Spring Boot request handling and static rate limiter | Implemented and exercised | Live HTTP `200`/`429` request tests |
| Traffic monitoring and EWMA | Implemented and checked | `119` consecutive pairs; maximum recurrence error approximately `1.11 × 10⁻¹⁶` |
| Python FastAPI ML service | Implemented and exercised | Health, model information and detection endpoints checked |
| Isolation Forest assessment | Integrated and exercised | Backend feature vector assessment matched its corresponding backend history record |
| Adaptive decision engine and dynamic limit updates | Implemented and exercised | Live decision history and limit changes observed |
| React dashboard | Implemented | Eight pages: Overview, Rate Limiting, Traffic Monitoring, Anomaly Detection, Adaptive Decisions, Target APIs, API Gateway and System Status |
| Dashboard history | Implemented using bounded relational storage | Survives browser refresh and backend restarts; H2 file mode by default |
| Saved API targets and paced traffic runs | Implemented | CRUD, outbound probes, async runs, durable run history and React UI |
| Per-target limit recommendations | Implemented | Rule-based advisory from the latest five completed runs; explicit manual apply |
| Public API gateway | Implemented and tested | `/gateway/{targetId}/**` forwards real HTTP; gateway UI with cURL copy and header/body viewer; 9 backend integration tests plus 7 frontend gateway tests |
| Redis-backed counter/state components | Implemented and locally tested | `26` focused local Redis tests passed; full Java suite also passed with local Redis |
| Local two-instance Redis demo | Completed | Shared counter and shared adaptive limit observed on local ports `8080` and `8081` |
| Docker/Testcontainers Redis verification | Completed in the 2026-12-05 full-suite run | Disposable Redis Testcontainers started and Redis-dependent tests ran |
| Full automated regression | Passing (current working tree) | Backend `539` tests, frontend `32` tests, ML `83` tests, standalone traffic-client `9` tests; all with 0 failures |
| Full production-style distributed deployment | Not demonstrated | Local Redis demo is not a full production deployment |
| Comparative evaluation | Harness exists and tests pass | Published synthetic artifacts predate safety corrections and have not been regenerated |

### 13.1 Verification provenance and configuration separation

Do not combine results from different configurations into one claim:

| Context | Configuration | Status |
|---|---|---|
| Frozen research-paper experiment | `evaluation/profile-freeze.json` (30s observation interval, canonical 20 RPS normal profile, frozen Isolation Forest `IsolationForest:c=0.05;n=200;rs=42;ts=2000;w=30`, decision threshold `0.5748346504015881`) | Historical paper metrics are preserved unchanged in the excluded research-paper files; not re-run for this repository publication |
| Historical 2-second local verification (Sections 14.2–14.5 and `VERIFICATION.md`) | `monitoring.observation-interval=2s`, `adaptive.cooldown-seconds=0`, local Redis on port `6380`, initial limit `5` | Dated local observations (`120` decisions, `5→4→3→2→1`); **not** the frozen research configuration and **not** the current 30-second local gateway default |
| Current local demonstration (30-second gateway configuration) | Base `application.yml` (`monitoring.observation-interval=30s`, `adaptive.cooldown-seconds=10`, `gateway.adaptive.observation-interval=30s`) with the standalone external traffic client and controlled five-stage local E2E | Demonstrates request enforcement, adaptation and recovery locally; no public deployment |

**Dashboard polling does not generate traffic.** The React dashboard reads monitoring, status and history endpoints (`/api/metrics`, `/api/adaptive/status`, `/api/system-status`, `/api/history`, etc.) that are excluded from request filtering and monitoring. Only actual HTTP requests sent to `/api/demo` or through `/gateway/{targetId}/**` (for example by `traffic-clients/external-traffic-client.mjs` or `scripts/live-traffic.ps1`) produce monitored traffic and adaptive decisions.

**Known low-absolute-rate Isolation Forest limitation.** The frozen model was trained on synthetic normal traffic centered near `20 RPS`. At very low absolute rates, the Java feature mapper's EWMA baseline (`burst_ratio`) decays far below the training baseline, so 2–4 legitimate requests in a 30-second window can produce a `burst_ratio` above the training p95 (~`2.19`) and a score above the frozen threshold `0.5748346504015881`, causing a conservative limit reduction without a real spike (`ml-service/README.md`, Section 10; `ml-service/tests/test_low_rate_behavior.py`). The model and threshold are intentionally unchanged; this is a documented known limitation, not a detection capability.

## 14. Testing and Verification

### 14.1 Test Commands

```powershell
# Java tests (Redis integration tests use Testcontainers when Docker is available)
.\mvnw.cmd clean test

# Optional: Java tests against an isolated local Redis instance
$env:REDIS_HOST='localhost'
$env:REDIS_PORT='6379'   # choose an unused isolated port; do not flush existing data
.\mvnw.cmd test

# Python ML tests
cd ml-service
python -m pytest -q
cd ..

# Frontend tests, typecheck and production build
cd frontend
npm ci
npm test -- --run
npm run typecheck
npm run build
cd ..

# Evaluation framework tests
python -m pytest evaluation/tests -q

# Standalone external traffic client tests (Node >= 18; no install required)
cd traffic-clients
npm test
```

### 14.2 Current Working-Tree Verification — 2026-12-03

This rerun covers the target registry, paced traffic runs, durable dashboard history and per-target recommendations. Python ML and evaluation suites were not rerun in this pass.

| Scope | Result |
|---|---|
| Java full suite | `56 suites`, `319 tests`, `0 failures`, `0 errors`, `0 skipped` |
| Frontend Vitest suite | `10 files`, `56 tests passed` |
| Frontend TypeScript typecheck | Passed |
| Frontend production build | Passed (`Vite v6.4.6`, `2104 modules`, `38.11s`) |

### 14.3 Previous Release Validation — 2026-11-18

These were the latest full release-validation runs before the 2026-12-03 rerun.

| Scope | Result |
|---|---|
| Java full suite with local Redis on `6380` | `35 suites`, `187 tests`, `0 failures`, `0 errors`, `0 skipped` |
| Java full suite without Redis | `35 suites`, `187 tests`, `177 passed`, `0 failures`, `0 errors`, `10 skipped` |
| Focused Redis integration suite | `26 tests`, `0 failures`, `0 errors`, `0 skipped` |
| Python ML service | `76 passed`, `1 warning` |
| Frontend Vitest suite | `7 files`, `23 tests passed` |
| Frontend TypeScript typecheck | Passed |
| Frontend production build | Passed |
| Evaluation framework | `37 passed` |

The Java “without Redis” run discovered the same `187` tests as the Redis-enabled run; `10` Redis-dependent tests skipped because no Redis/Docker test environment was supplied. The Redis-enabled run executed all `187` tests.

### 14.4 Earlier Results — Retained for Traceability

| Scope | Result |
|---|---|
| Earlier Java full suite with local Redis | `144 passed`, `0 skipped`, `0 failures` |
| Earlier Java full suite without Redis | `134 passed`, `10 skipped`, `0 failures` |
| Earlier Redis-only tests | `10 passed`, `0 failures`, `0 errors` |
| Earlier Python ML service run | `76 passed` |
| Earlier evaluation framework run | `37 passed` |

Do not add earlier counts to the latest counts; they are separate runs from different project phases.

### 14.5 Live Functional Verification

The following were verified against running services:

- All services reachable: backend `8080`, frontend `5173`, ML `8000` → HTTP `200`.
- Six dashboard pages rendered: Overview, Rate Limiting, Traffic Monitoring, Anomaly Detection, Adaptive Decisions and System Status.
- Rate limiting: `5 allowed` at limit `5`, then HTTP `429`; a later run at adaptive limit `4` produced `4 allowed` then `429`.
- `Retry-After` and rate-limit headers were checked.
- A request-tester run observed an adaptive limit change while the run was in progress.
- EWMA: `119` consecutive pairs with α = `0.3`; maximum recurrence error `1.11022302462516E-16`.
- ML: `/detect` normal score `0.5633162533577502`, extreme anomaly score `0.82350943484316`, invalid payload HTTP `422`.
- The backend’s latest feature vector matched the corresponding direct `/detect` score with difference `0`.
- Adaptive decisions: `120` observations with `4 DECREASE_LIMIT` and `116 KEEP_LIMIT`; observed path `5→4→3→2→1`.
- CSV export: traffic, anomaly, decision and correlation CSVs with BOM, correct headers and `120` data rows each.
- Empty history after backend restart was displayed without fabricated records.
- Backend-offline and stale-data states were exercised.
- The dashboard recovered after the backend restarted.

These are observations from the reported verification runs, not universal performance guarantees.

See [`VERIFICATION.md`](VERIFICATION.md) for detailed Redis and release verification notes.

## 15. Redis Live Demo

A local Redis live demo was executed with two backend instances sharing one Redis prefix (`rl-demo-20261118`):

- Backend `8080` ran in Redis mode.
- A temporary second backend ran on `8081` with the same Redis host, port and key prefix.
- Both instances reported `store=REDIS`, `status=ready`, detail `Redis PING succeeded.` and fallback mode `OPEN`.
- With one client alternating requests between `8080` and `8081`, the fixed window produced `4 allowed` and `6 HTTP 429`, proving a shared counter.
- The adaptive limit changed from `5→4` during the burst because of `TRAFFIC_SPIKE`; this was expected behaviour.
- Both instances later reported the same current limit (`3`), proving shared adaptive-limit storage.
- Dashboard System Status showed `Redis store`, `Redis PING succeeded.` and `Store configuration REDIS`.

The temporary `8081` backend was stopped after the proof. This was a local two-instance demonstration; it is not a full production-style distributed deployment. No source or configuration files were changed by the live demo.

## 16. Known Limitations and Future Work

### Known Limitations

1. The Isolation Forest model uses synthetic training data; real-world accuracy is not established.
2. Adaptive limit changes are global, not independently maintained per client.
3. Dashboard history is bounded and persisted in the relational database; it is not Redis-backed.
4. The frozen Isolation Forest model can flag legitimate very low-absolute-rate traffic (2–4 requests per 30-second window) as anomalous because of `burst_ratio` train/serve skew; see Section 13.1.
5. A full production-style multi-instance distributed deployment was not demonstrated; only a local two-instance shared-state demo was performed.
6. Redis mode has no dedicated health endpoint; use `/api/system-status`.
7. Adaptive evaluation uses the leader instance’s local monitoring snapshot, not cluster-wide metric aggregation.
8. Time-range filtering controls and filtered CSV generation were checked, but actual row exclusion could not be demonstrated because the retained history span was shorter than the minimum five-minute filter.
9. When the backend is stopped, the Vite development proxy can return HTTP `500`, producing a less precise error message than a network-unreachable response.
10. `X-Client-Id` is not authenticated; unsafe IDs are hashed for storage and in-memory client state is bounded with LRU eviction.
11. Evaluation and ML data are synthetic/open-loop only, not production traffic or real incidents.
12. Earlier published synthetic results predate recent safety corrections and have not been regenerated.
13. Adaptive thresholds and step sizes require further experimental tuning.
14. Decision/anomaly co-occurrence does not establish causation.
15. Gateway per-target EWMA adaptive limiting is implemented (gateway.adaptive.*, Redis-shared state supported) but is disabled by default and must be enabled/tuned for the target traffic pattern.
16. Gateway redirect handling is bounded and re-validated per hop; open redirects to disallowed addresses are blocked rather than followed.
17. Gateway header-injection blocking, private-network blocking under `app.outbound.allow-unsafe-targets=false`, and two-backend Redis gateway enforcement are covered by unit tests but not all by end-to-end JUnit tests.

### Future Work

- Expand Docker/Testcontainers Redis coverage to multi-instance gateway enforcement and outage scenarios.
- Demonstrate a full production-style multi-instance deployment.
- Consider per-client adaptive limit management.
- Improve backend-unavailable error presentation.
- Use a suitable test configuration to verify longer time-range row exclusion.
- Re-run and publish comparative static-versus-adaptive evaluation results after final integration changes.
- Tune thresholds using repeatable experiments.
- Evaluate real-world or better-labelled traffic data.
- Apply adaptive limit decisions to individual gateway targets rather than only the global inbound limiter.
- Add end-to-end tests for two-backend Redis gateway enforcement, ML-unavailable gateway fallback and blocked private-network targets.

## 17. Research Evaluation Plan

The project compares static and adaptive rate limiting under repeatable traffic scenarios.

### Traffic Scenarios

1. **Normal Traffic:** Regular request patterns.
2. **Sudden Traffic Spike:** Rapid increase in request volume.
3. **Error-Heavy Traffic:** Increased error rate.
4. **Recovery Phase:** Traffic returns towards normal after a burst or unusual period.

### Evaluation Metrics

- Legitimate-request rejection rate.
- Anomaly detection precision, recall and F1-score where labelled data is available.
- False-positive rate.
- Throughput.
- p50 and p95 response latency.
- Detection time.
- Adaptation time.
- Recovery behaviour.

Report measured results, test configuration, sample sizes and limitations.

Do not claim adaptive mode is superior unless the results support that conclusion. A lower request limit can reject legitimate traffic as well as anomalous traffic.

## 18. Running the Project Locally

### Prerequisites

- JDK 17.
- Maven Wrapper (`mvnw` / `mvnw.cmd`) included.
- Python 3.14 (matches `ml-service/Dockerfile`; at least 3.12 is required by the pinned `numpy==2.5.4` and `scipy==1.18.1`).
- Node.js and npm for the React frontend.
- Git.
- Redis only when running the Redis-backed configuration.

Clone the repository:

```bash
git clone https://github.com/pragya638/adaptive-rate-limiter.git
cd adaptive-rate-limiter
```

### 18.1 Start the Spring Boot Backend

Windows:

```powershell
.\mvnw.cmd spring-boot:run
```

Linux/macOS:

```bash
./mvnw spring-boot:run
```

Default backend URL: `http://localhost:8080`.

To enable adaptive mode locally with the current 30-second configuration:

```powershell
.\mvnw.cmd spring-boot:run --args="--adaptive.enabled=true --monitoring.observation-interval=30s --adaptive.cooldown-seconds=10"
```

For Redis-backed shared state, start an isolated Redis instance and set `REDIS_HOST`/`REDIS_PORT` (and `REDIS_PASSWORD` if authentication is enabled), or use the Compose stack in Section 18.6. The historical 2-second / zero-cooldown / port `6380` settings apply only to dated verification records (Section 13.1); do not copy them into a fresh setup.

### 18.2 Start the Python ML Service

Open another terminal:

```powershell
cd ml-service
python -m venv .venv
.\.venv\Scripts\Activate.ps1
python -m pip install -r requirements.txt
python -m uvicorn app.main:app --reload --port 8000
```

On Linux/macOS:

```bash
cd ml-service
python3 -m venv .venv
source .venv/bin/activate
python -m pip install -r requirements.txt
python -m uvicorn app.main:app --reload --port 8000
```

ML service URL: `http://localhost:8000`.

Interactive API documentation: `http://localhost:8000/docs`.

Set `ML_OBSERVATION_INTERVAL_SECONDS` to match the Spring Boot `monitoring.observation-interval` when intervals are changed.

### 18.3 Start the React Dashboard

Open another terminal:

```bash
cd frontend
npm ci
npm run dev
```

`npm install` also works if no lockfile-based install is desired.

The Vite development server commonly uses `http://localhost:5173`. Use the port printed by Vite if it selects a different one. The frontend expects backend APIs to be available through its configured API client/proxy.

### 18.4 Redis

For Redis-backed operation, start a Redis server and set `REDIS_HOST`, `REDIS_PORT` (base default `localhost:6379`; Compose uses the private `redis:6379` service) and `REDIS_PASSWORD` when authentication is enabled.

Starting Redis does not automatically switch the application from memory mode to Redis mode. Set `rate-limit.store=redis` explicitly.

### 18.5 Gateway quick start (local demo)

The gateway forwards to registered HTTP targets. For a dependency-free local walkthrough, run the bundled stub upstream and seed the local demo targets (local development profile only):

Terminal 1:

```bash
node scripts/demo-upstream.js
```

Terminal 2 (Windows):

```powershell
$env:MANAGEMENT_ENABLED = "true"
$env:MANAGEMENT_API_KEY = "<generated-management-key>"
$env:GATEWAY_REPLAY_API_KEY = "<generated-client-key>"
.\mvnw.cmd spring-boot:run --args="--demo.seed-targets=true --app.outbound.allow-local-stub=true"
```

`demo.seed-targets=true` registers three local demo targets pointing at `http://127.0.0.1:9090/ping`, and `app.outbound.allow-local-stub=true` is a narrow, local-only `SsrfGuard` exception for that exact stub URL. Never enable either flag in production: `application-prod.yml` hard-codes `allow-local-stub: false` and an empty `header-only-clients` list.

List targets with `GET http://localhost:8080/api/apis` and header `X-Management-Key: <generated-management-key>`, note a target id, then send a key-based gateway request:

```powershell
$targetId = <registered-target-id>
curl.exe -i "http://localhost:8080/gateway/$targetId" `
  -H "X-Client-Id: traffic-replay" `
  -H "X-API-Key: $env:GATEWAY_REPLAY_API_KEY"
```

The response is the upstream body plus `X-RateLimit-*`, `X-Gateway-Upstream-Status` and `X-Gateway-Latency-Ms` headers. Repeated calls beyond the configured limit return `429` with `X-Gateway-Error: gateway-rate-limited` and never reach the upstream. The same flow is available interactively on the dashboard **API Gateway** page, including copy-as-cURL and a Body/Headers response viewer. To generate sustained controlled traffic, use `traffic-clients/external-traffic-client.mjs` as documented in [`traffic-clients/README.md`](traffic-clients/README.md).

`scripts/live-traffic.ps1` is a local development harness that registers a target through the management API and sends sustained mixed-rate traffic to `/gateway/{targetId}`. Its default upstream is the offline loopback stub `http://127.0.0.1:9090/ping` started above. To use a public read-only upstream instead, pass `-TargetUrl "https://jsonplaceholder.typicode.com/posts/1" -TargetName "JSONPlaceholder (live)" -ResetTarget`; all other parameters (`-FrontendPort`, `-ClientId`, `-ApiKey`, `-ManagementKey`, `-IntervalMs`, `-DurationSeconds`, etc.) are unchanged. Production deliberately blocks loopback targets (`app.outbound.allow-local-stub: false`), so use `external-traffic-client.mjs` against the public HTTPS gateway for live deployment traffic.

In production, supply client keys through a secret manager, keep `CLIENT_TRUSTED_IDS` empty and never trust header-only clients or register arbitrary public targets. Never commit real keys.

### 18.6 Production Docker Compose (Local / Single Ubuntu VM)

The production-style stack is defined in docker-compose.yml (frontend, backend,
Redis and ML). Only the frontend publishes a host port; Redis, the backend and ML
remain on the private `arl-private` network. docker-compose.prod.yml adds a
public-HTTPS Caddy overlay for a single Ubuntu VM.

#### Required environment variables (generate; do not commit)

Copy .env.example to .env (.env is gitignored). Generate real values:

```bash
# APP_SECRETS_KEY: REQUIRED in prod. Base64 that decodes to 16, 24, or 32 bytes.
# The backend fails startup if missing/invalid/wrong length.
openssl rand -base64 32   # -> APP_SECRETS_KEY (32 bytes)

# MANAGEMENT_API_KEY: REQUIRED in prod to protect /api/apis/** and /api/tests/**.
openssl rand -base64 32   # -> MANAGEMENT_API_KEY

# REDIS_PASSWORD: REQUIRED by compose (Redis --requirepass + backend auth + healthcheck).
openssl rand -base64 24   # -> REDIS_PASSWORD

# Smoke-test credentials (used by scripts/smoke-test.ps1; generate random values).
openssl rand -base64 24   # -> SMOKE_API_KEY
openssl rand -base64 24   # -> SHARED_SMOKE_API_KEY
```

Also set FRONTEND_PORT (default 8080) and APP_DOMAIN (public DNS name, HTTPS mode only).
Keep VITE_API_BASE_URL empty for same-origin /api,/ml/health,/readyz proxying. Keep SPRING_APPLICATION_JSON empty in production; startup fails closed if it disables management, gateway client-key, or client-identity protection.

#### Local / smoke-test (unchanged)

```powershell
Copy-Item .env.example .env   # fill generated values
docker compose up -d --build
.\scripts\smoke-test.ps1      # verifies http://127.0.0.1:${FRONTEND_PORT}
docker compose down
```

#### Single Ubuntu VM (public HTTPS) deployment

Prerequisites: Ubuntu VM, DNS A/AAAA record for APP_DOMAIN pointing to the VM, firewall
ports 80/tcp and 443/tcp open (and SSH as needed). Do not publish Redis/ML/backend ports.

```bash
# install Docker Engine + Compose plugin (official Docker repo), then:
git clone https://github.com/pragya638/adaptive-rate-limiter.git && cd adaptive-rate-limiter
cp .env.example .env
# edit .env: set APP_SECRETS_KEY, MANAGEMENT_API_KEY, REDIS_PASSWORD,
#            SMOKE_API_KEY, SHARED_SMOKE_API_KEY and APP_DOMAIN;
#            keep VITE_API_BASE_URL empty.
chmod +x scripts/deploy-ubuntu.sh scripts/backup-volumes.sh
./scripts/deploy-ubuntu.sh --smoke
./scripts/deploy-ubuntu.sh --public
```

What this does: validates required env vars without printing secrets; builds/starts
docker-compose.yml + docker-compose.prod.yml (Caddy profile public); binds frontend to
loopback (127.0.0.1:${FRONTEND_PORT}) while Caddy serves public 80/443 with automatic TLS;
only `/ml/health` is proxied publicly, keeping ML detection and model metadata private;
waits for health and runs local health checks. In local mode `--smoke` also runs
smoke-test.ps1 (needs pwsh); in public mode full PowerShell smoke is skipped because it is a local-only harness.

Manual equivalent:
```powershell
docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile public up -d --build
curl -fsS http://127.0.0.1:${FRONTEND_PORT}/livez
curl -fsS https://<your-domain.example.com>/readyz
```

#### Persistence, restart, backup/restore

- Volumes: `backend-data` (H2 file /app/data/ratelimiter, targets/history/runs) and
  `redis-data` (AOF+RDB, counters/adaptive state). Both survive restarts and container recreation.

- Restart: docker compose -f docker-compose.yml -f docker-compose.prod.yml --profile public up -d
- Backup: ./scripts/backup-volumes.sh /path/outside/the/repo/backups (stops not required; for strict H2 consistency stop backend first). Keep backup archives outside the working tree: `backups/` is not gitignored and archives may contain application data or target credentials.
- Restore (example, backend stopped): docker run --rm -v adaptive-rate-limiter_backend-data:/data -v ${PWD}/backups:/b alpine sh -c "cd /data && tar -xzf /b/backend-data-<ts>.tar.gz".
- Limitation: H2 is single-instance only; dashboard history/targets/runs are instance-local and
  Redis does not make H2 consistent across replicas. Use PostgreSQL (DB_URL/DB_DRIVER) only if
  multi-replica or external durable DB is required.

#### Common deployment errors

- Backend exits "APP_SECRETS_KEY..." -> set valid base64 16/24/32-byte key.
- Compose error about REDIS_PASSWORD/APP_DOMAIN -> missing required env var.
- /readyz 503 -> Redis/ML not healthy or wrong config; check docker compose ... ps and logs.
- Caddy cert not issued -> DNS not pointing to VM or ports 80/443 blocked.
- Smoke test fails on Ubuntu -> install PowerShell (pwsh) or run scripts/smoke-test.ps1 from Windows against the deployed URL.

Security requirements enforced by configuration:

- APP_SECRETS_KEY is mandatory under the prod profile. The backend fails to
  start if it is missing, not valid Base64, or does not decode to 16/24/32 bytes
  (SecretCipher). The insecure development-key fallback applies only outside
  prod.
- REDIS_PASSWORD is mandatory for the compose stack. Redis starts with
  --requirepass, the backend authenticates with the same value, and the Redis
  health check uses REDISCLI_AUTH.
- VITE_API_BASE_URL stays empty. The browser uses same-origin /api, /ml and
  /readyz, which the Nginx container proxies to the private services; no CORS
  configuration is needed.
- Public mode exposes only Caddy 80/443; frontend binds loopback; Redis/ML/backend have no host ports.

## 19. Project Contribution

The project’s contribution is an integrated prototype and controlled evaluation of:

1. Conventional API rate-limit enforcement.
2. EWMA-based traffic trend analysis.
3. Isolation Forest anomaly assessment.
4. Bounded adaptive rate-limit decisions.
5. Dashboard visibility into traffic, anomaly assessments and decisions.
6. Comparison of static and adaptive behaviour under controlled scenarios.

The project also documents practical limitations such as false positives, legitimate-request rejection, recovery behaviour, global adaptation, bounded process-local history and non-durable Redis history claims.

## 20. Project Information

**Project Title:** AI-Driven Adaptive API Rate Limiter

**Repository:** https://github.com/pragya638/adaptive-rate-limiter

**Academic Programme:** B.Tech Computer Science and Engineering

**Academic Session:** 2026–2027

**Institution:** Raj Kumar Goel Institute of Technology, Ghaziabad
