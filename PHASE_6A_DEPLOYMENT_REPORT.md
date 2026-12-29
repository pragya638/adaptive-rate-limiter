# PHASE 6A — Deployment Report

**Project:** AI-Driven Adaptive API Rate Limiter  
**Phase:** 6A Production Wiring and Deployment Preparation  
**Date:** 2026-11-26  
**Branch/HEAD:** `feature/complete-adaptive-rate-limiter` / `3cd6a7f` (dirty working tree preserved)  
**Scope:** Deployment wiring, configuration, verification, and documentation only. No rate-limiting/EWMA/Isolation Forest/adaptive-decision algorithms changed.

## Status legend

- **VERIFIED** — executed and passed in this session/environment.
- **IMPLEMENTED_NOT_VERIFIED** — implementation present/reused, but not executed end-to-end in this environment.
- **PARTIALLY_IMPLEMENTED** — present but with known gaps/constraints.
- **BLOCKED** — cannot be executed due environment/external dependency.
- **FAILED** — executed and failed.

## 1. Deployment blockers found

| Blocker (Phase 0 / current) | Current state | Status | Evidence / notes |
|---|---|---|---|
| No production Spring profile / env-driven config | `application-prod.yml` exists with env placeholders; `application.yml` keeps local defaults and env overrides for port/Redis/ML. | IMPLEMENTED_NOT_VERIFIED | `src/main/resources/application-prod.yml`, `src/main/resources/application.yml` |
| Demo/test client identities in prod | Prod profile defaults to no header-only demo IDs (`CLIENT_TRUSTED_IDS` empty) and empty API key map; local dev keeps test IDs. | IMPLEMENTED_NOT_VERIFIED | `application-prod.yml:47-56`, `application.yml:35-46` |
| Hardcoded localhost service communication | Prod uses env/service names (`REDIS_HOST`, `ML_SERVICE_BASE_URL` default `http://ml:8000`); frontend uses same-origin defaults. Local dev still defaults localhost. | VERIFIED (static/config) | config scan; compose uses `redis`, `ml`, `backend` |
| Frontend prod routing/CORS gap | Vite dev proxy only for dev; production uses nginx same-origin `/api`, `/ml/health`, `/readyz`; frontend build uses relative URLs by default. No CORS added; same-origin proxy makes it unnecessary. | IMPLEMENTED_NOT_VERIFIED | `frontend/nginx.conf`, `frontend/src/api/client.ts`, `frontend/.env.example` |
| Redis production config/health/persistence | Redis service in compose with AOF/RDB, password command, healthcheck, named volume, private network; readiness checks Redis in redis mode. | IMPLEMENTED_NOT_VERIFIED | `docker-compose.yml`, `redis/redis.conf`, `ReadinessService.java` |
| No readiness/liveness probes | `/livez` and `/readyz` implemented; `/readyz` checks required deps by mode; startup verifier can fail fast. | VERIFIED (code/tests/static) | `ProbeController.java`, `ReadinessService.java`, `DeploymentStartupVerifier.java` |
| `/api/health` static only | `/api/health` remains lightweight liveness-style endpoint; deployment readiness is handled by `/readyz`. | PARTIALLY_IMPLEMENTED | static health by design; `/readyz` covers dependency readiness |
| No Docker/compose/reverse proxy | Dockerfiles, compose, nginx, redis config, smoke scripts exist and were reused. Compose config validates. | VERIFIED (config) / BLOCKED (runtime) | `docker compose config --quiet` exit 0; daemon unavailable |
| No env var documentation | `.env.example` documents placeholders only; no secrets committed. | VERIFIED | `.env.example` |
| No automated container smoke evidence | Smoke scripts exist; Docker daemon unavailable so container smoke not executed. | BLOCKED | `docker info` failed: daemon not running |
| Two-backend shared Redis counter/adaptive state | Redis-backed store/lock integration tests exist in codebase; compose has `backend-2` scale-test profile and smoke script checks. Not executed. | IMPLEMENTED_NOT_VERIFIED / BLOCKED | `docker-compose.yml` `backend-2`, `scripts/smoke-test.ps1` |

## 2. Changes implemented

No production code/config refactor was required beyond verification and reporting. The working tree already contained substantial Phase 6A deployment wiring (many files modified/untracked before this session). I preserved all existing changes and did **not** overwrite or revert them.

Actions performed in this session:
- Inspected Phase 0 audit, git state, configs, Docker/frontend/ML/health/readiness/smoke files.
- Validated Docker/Compose availability: Docker CLI/Compose installed; Docker daemon unavailable.
- Ran feasible verification: frontend build, frontend tests, ML pytest, Maven compile/test-compile, targeted Maven tests, compose config validation, static config scans.
- Created this report: `PHASE_6A_DEPLOYMENT_REPORT.md`.

No algorithm changes were made to rate limiting, EWMA, Isolation Forest, or adaptive decision logic.

## 3. Files created or modified

### Created by this session
| File | Purpose | Status |
|---|---|---|
| `PHASE_6A_DEPLOYMENT_REPORT.md` | Phase 6A deployment report | VERIFIED (created) |

### Pre-existing modified/untracked deployment-relevant files (preserved, not overwritten)
| File | Status | Notes |
|---|---|---|
| `src/main/resources/application.yml` | Modified, preserved | Local defaults + env overrides; contains dev identities/API-key config. |
| `src/main/resources/application-prod.yml` | Untracked, preserved | Production profile, env-driven, startup verification flag. |
| `.env.example` | Untracked, preserved | Placeholder env vars; no secrets. |
| `Dockerfile` | Untracked, preserved | Backend multi-stage build. |
| `ml-service/Dockerfile` | Untracked, preserved | FastAPI/Uvicorn container. |
| `frontend/Dockerfile` | Untracked, preserved | Build + nginx serve. |
| `frontend/nginx.conf` | Untracked, preserved | Same-origin `/api`, `/ml`, `/readyz`, SPA fallback. |
| `docker-compose.yml` | Untracked, preserved | Redis/ML/backend/frontend, healthchecks, volume, private network, scale-test backend-2. |
| `redis/redis.conf` | Untracked, preserved | AOF/RDB persistence, private-network assumptions. |
| `src/main/java/com/example/ratelimiter/controller/ProbeController.java` | Untracked, preserved | `/livez`, `/readyz`. |
| `src/main/java/com/example/ratelimiter/observability/ReadinessService.java` | Untracked, preserved | Dependency readiness by selected mode. |
| `src/main/java/com/example/ratelimiter/observability/ReadinessDto.java` | Untracked, preserved | Readiness DTO. |
| `src/main/java/com/example/ratelimiter/observability/DeploymentStartupVerifier.java` | Untracked, preserved | Fail-fast startup dependency verification. |
| `frontend/src/api/client.ts` | Modified, preserved | Same-origin/base URL handling, error/proxy handling. |
| `frontend/vite.config.ts` | Modified, preserved | Dev proxy/error handling; not prod routing. |
| `frontend/.env.example` | Modified, preserved | Same-origin prod defaults. |
| `scripts/smoke-test.ps1` | Untracked, preserved | Compose smoke test incl. two-backend shared state. |
| `scripts/smoke-test-local.ps1` | Untracked, preserved | Local/non-compose smoke checks. |

> The repository has many other modified/untracked files outside Phase 6A scope; all preserved.

## 4. Environment variables required

Source: `.env.example` (placeholders only). Do not commit real secrets.

| Area | Variables | Required | Notes |
|---|---|---:|---|
| General/Spring | `SPRING_PROFILES_ACTIVE`, `SERVER_PORT`, `LOG_LEVEL`, `APP_LOG_LEVEL`, `SCHEDULING_POOL_SIZE` | Yes for prod profile | `SPRING_PROFILES_ACTIVE=prod` |
| Redis | `REDIS_HOST`, `REDIS_PORT`, `REDIS_DATABASE`, `REDIS_USERNAME`, `REDIS_PASSWORD`, `REDIS_TLS`, `REDIS_TIMEOUT`, `REDIS_CONNECT_TIMEOUT`, `REDIS_KEY_PREFIX`, `REDIS_TTL_GRACE`, `REDIS_FAILURE_MODE`, `REDIS_FAILURE_LOG_INTERVAL_SECONDS`, `REDIS_HOST_PORT` | `REDIS_HOST`,`REDIS_PASSWORD` for secured deployment | `REDIS_PASSWORD` secret; `REDIS_HOST_PORT` debug only |
| Rate limit/adaptive | `RATE_LIMIT_STORE`, `RATE_LIMIT_MAX_REQUESTS`, `RATE_LIMIT_WINDOW`, `RATE_LIMIT_MAX_TRACKED_CLIENTS`, `MONITORING_EWMA_ALPHA`, `MONITORING_OBSERVATION_INTERVAL`, `DASHBOARD_HISTORY_MAX_RECORDS`, `ADAPTIVE_ENABLED`, `ADAPTIVE_COOLDOWN_SECONDS`, `ADAPTIVE_EVALUATION_LOCK_TTL_SECONDS`, `ADAPTIVE_MIN_LIMIT`, `ADAPTIVE_MAX_LIMIT`, `ADAPTIVE_INITIAL_LIMIT`, `ADAPTIVE_INCREASE_STEP`, `ADAPTIVE_DECREASE_STEP`, `ADAPTIVE_DECREASE_FRACTION`, `ADAPTIVE_RECOVERY_STEP`, `ADAPTIVE_RECOVERY_WINDOWS`, `ADAPTIVE_ANOMALY_CONFIRMATION_WINDOWS`, `ADAPTIVE_GROWTH_CONFIRMATION_WINDOWS` | Recommended | Prod defaults enable redis+adaptive |
| Startup guard | `VERIFY_DEPENDENCIES_ON_STARTUP` | Recommended | Fails startup if required Redis/ML deps unavailable |
| Client identity | `CLIENT_IDENTITY_ENABLED`, `CLIENT_TRUSTED_IDS`, `RATE_LIMIT_CLIENT_IDENTITY_API_KEYS_<CLIENT>=...` | At least one trusted client key for smoke/prod access | No demo/test IDs in prod profile; keys injected via secret manager |
| ML service | `ML_SERVICE_ENABLED`, `ML_SERVICE_BASE_URL`, `ML_CONNECT_TIMEOUT_MS`, `ML_READ_TIMEOUT_MS`, `ML_HOST`, `ML_PORT`, `ML_LOG_LEVEL`, `ML_CONTAMINATION`, `ML_N_ESTIMATORS`, `ML_RANDOM_STATE`, `ML_TRAINING_SAMPLES`, `ML_OBSERVATION_INTERVAL_SECONDS` | Yes when adaptive/ML enabled | Internal URL in compose: `http://ml:8000` |
| Frontend/proxy | `FRONTEND_PORT`, `VITE_API_BASE_URL`, `VITE_ML_HEALTH_URL` | `FRONTEND_PORT` for compose | `VITE_*` are build-time; keep same-origin defaults |
| Smoke tests | `SMOKE_CLIENT_ID`, `SMOKE_API_KEY`, `SHARED_SMOKE_API_KEY` | For smoke scripts only | Secrets/placeholders only |

## 5. Local production-mode startup instructions

### A. Docker Compose (preferred, private network) — IMPLEMENTED_NOT_VERIFIED / BLOCKED runtime

Prereqs: Docker Desktop/daemon running. **Blocked in this session** because daemon unavailable.

```powershell
# From repo root
Copy-Item .env.example .env
# Edit .env placeholders (REDIS_PASSWORD, SMOKE_API_KEY, SHARED_SMOKE_API_KEY, etc.)
docker compose config --quiet
docker compose up -d --build
docker compose ps
# Smoke test (after setting keys):
.\scripts\smoke-test.ps1 -SmokeApiKey "<SMOKE_API_KEY>" -SharedSmokeApiKey "<SHARED_SMOKE_API_KEY>"
```

Optional shared-state second backend:
```powershell
docker compose --profile scale-test up -d backend-2
```

### B. Local process startup (no Docker daemon required for app processes; Redis/ML still required)

```powershell
# 1) Redis (must be reachable; provide REDIS_HOST/PORT/PASSWORD as needed)
# 2) ML service
cd ml-service
.\.venv\Scripts\Activate.ps1  # or install deps in venv
$env:ML_HOST="127.0.0.1"; $env:ML_PORT="8000"
uvicorn app.main:app --host $env:ML_HOST --port $env:ML_PORT

# 3) Backend (new shell)
$env:SPRING_PROFILES_ACTIVE="prod"
$env:REDIS_HOST="localhost"; $env:REDIS_PORT="6379"
$env:ML_SERVICE_BASE_URL="http://127.0.0.1:8000"
$env:RATE_LIMIT_STORE="redis"; $env:ADAPTIVE_ENABLED="true"
$env:VERIFY_DEPENDENCIES_ON_STARTUP="true"
$env:RATE_LIMIT_CLIENT_IDENTITY_API_KEYS_SMOKE="<generated-secret>"
.\mvnw.cmd -DskipTests package
java -jar target\adaptive-rate-limiter-0.1.0.jar

# 4) Frontend prod build + serve behind same-origin proxy (recommended nginx/caddy)
cd frontend
npm ci
npm run build
# Serve dist with reverse proxy routing /api -> backend, /ml -> ml, /readyz -> backend
```

## 6. Smoke-test results

| Check | Status | Evidence |
|---|---|---|
| Docker CLI/Compose installed | VERIFIED | `Docker version 29.9.2`, `Docker Compose version v5.6.0` |
| Docker daemon available | FAILED (environment) | `docker info` failed: cannot connect to `dockerDesktopLinuxEngine` pipe; daemon not running |
| Compose config validates | VERIFIED | `docker compose config --quiet` exit 0 |
| Frontend production build | VERIFIED | `cd frontend; npm run build` passed; `dist/index.html` generated |
| Frontend tests | VERIFIED | `cd frontend; npm test`: 9 files passed, 46 tests passed |
| ML service tests | VERIFIED | `cd ml-service; .venv\Scripts\python.exe -m pytest -q`: 76 passed, 1 warning |
| Backend compile | VERIFIED | `.\mvnw.cmd -q -DskipTests compile` passed (exit 0) |
| Backend test-compile | VERIFIED | `.\mvnw.cmd -q -DskipTests test-compile` passed (exit 0) |
| Targeted backend tests (deployment/rate-limit/status) | VERIFIED | `SystemStatusIntegrationTest` 4/0/0/0; `SystemStatusServiceTest` 4/0/0/0; `ClientIdentityValidatorTest` 7/0/0/0; `RateLimitFilterDegradationTest` 3/0/0/0 |
| Backend starts with prod config | BLOCKED | Requires reachable Redis/ML/prod env; not started end-to-end in this session |
| FastAPI starts with prod config | IMPLEMENTED_NOT_VERIFIED | Startup/config present; pytest passed; no live uvicorn prod smoke run |
| Redis becomes healthy | BLOCKED | Docker daemon unavailable |
| Backend can connect to Redis | BLOCKED | No live Redis/compose runtime in this session |
| Backend can communicate with real FastAPI | BLOCKED | No live stack started |
| Frontend can reach `/api` through prod routing | BLOCKED | Requires running nginx+backend stack |
| `/api/demo` returns expected response | BLOCKED | Requires running stack with valid API key |
| 429 on limit exceeded | IMPLEMENTED_NOT_VERIFIED / BLOCKED | Filter logic/tests exist; no live prod-route smoke executed |
| `/api/metrics` valid | IMPLEMENTED_NOT_VERIFIED / BLOCKED | Endpoint exists; integration coverage present historically; no live smoke |
| `/api/adaptive/status` valid | IMPLEMENTED_NOT_VERIFIED / BLOCKED | Endpoint exists; no live smoke |
| Redis counters/adaptive limit shared across two backend instances | BLOCKED | Compose scale-test + smoke script exist; Docker daemon unavailable |

## 7. Remaining blockers

| Blocker | Status | Owner/action |
|---|---|---|
| Docker daemon not running | BLOCKED | Start Docker Desktop/Linux daemon, then run compose smoke tests. |
| Live compose smoke test not executed | BLOCKED | Run `scripts/smoke-test.ps1` with secrets from `.env`. |
| Two-backend shared Redis state not live-verified | BLOCKED | Run compose `--profile scale-test` and smoke script shared-state checks. |
| Production secrets/API keys provisioning | IMPLEMENTED_NOT_VERIFIED | Generate/inject keys via secret manager; do not commit. |
| Managed Redis/TLS/auth production endpoint | IMPLEMENTED_NOT_VERIFIED | Provision managed Redis or secured Redis; set `REDIS_*` env vars. |
| Public deployment/HTTPS/reverse proxy hosting | BLOCKED (approval/external) | Select platform and deploy only after explicit approval. |
| Full backend test suite / fresh evaluation | IMPLEMENTED_NOT_VERIFIED | Run full `mvnw test`, Python/frontend suites in CI, and smoke test against deployed environment. |

## 8. Recommended hosting architecture

**Recommended (practical, least integration risk): single Docker Compose-capable VM / container host** (e.g., Azure Container Apps environment, AWS ECS/Fargate with companion services, Fly.io Machines with private networking, or a small VM running Docker Compose) behind HTTPS reverse proxy.

| Component | Recommendation | Reason |
|---|---|---|
| Frontend + reverse proxy | Nginx container (existing) as public entrypoint | Same-origin `/api`, `/ml/health`, `/readyz`; avoids CORS; preserves private backend/ML. |
| Spring Boot backend | Private container/service | Java 17, env-driven prod profile, readiness/startup checks. |
| FastAPI ML | Private container/service | Internal only; no public exposure needed. |
| Redis | Managed Redis preferred (TLS/auth/persistence/backups) | Shared counters/adaptive state; better durability/ops than ad-hoc container for production. |
| HTTPS | Platform TLS termination or reverse proxy certs | Required for public deployment; secrets via env/secret manager. |

Do not use static-only frontend hosting without a reverse proxy/API host. Do not expose Redis/ML publicly. Do not enable adaptive mode without verified Redis+ML connectivity (`VERIFY_DEPENDENCIES_ON_STARTUP=true`).

## 9. Exact next steps for going live

1. **Start Docker daemon** and confirm: `docker info`.
2. **Create `.env` from `.env.example`**; generate strong secrets for `REDIS_PASSWORD`, `SMOKE_API_KEY`, `SHARED_SMOKE_API_KEY`, and any `RATE_LIMIT_CLIENT_IDENTITY_API_KEYS_*`; keep file gitignored.
3. **Validate stack config**: `docker compose config --quiet`.
4. **Bring up stack**: `docker compose up -d --build`; wait for healthy services.
5. **Run smoke test**: `.\scripts\smoke-test.ps1 -SmokeApiKey ... -SharedSmokeApiKey ...`; confirm `/api/demo`, 429, `/api/metrics`, `/api/adaptive/status`, Redis PING, and two-backend shared-state checks.
6. **Provision production Redis** (managed/TLS/auth/persistence) and set `REDIS_*`; keep `REDIS_FAILURE_MODE` appropriate (`closed` for strict correctness).
7. **Deploy behind HTTPS** with only frontend/proxy public; backend/ML/Redis private. Set `VITE_*` build args only if intentionally non-same-origin (then add CORS deliberately).
8. **Run full verification in CI**: backend full test suite, frontend tests/build, ML pytest, and smoke test against deployed environment.
9. **Obtain explicit approval before any public deployment/account creation/secret exposure**.

## 10. Final readiness summary

- **Ready now (verified):** compose config; frontend build/tests; ML tests; backend compile/test-compile; targeted backend deployment/status/identity/filter tests; env-driven config artifacts; same-origin proxy config; readiness/startup guard code.
- **Implemented but not live-verified:** full prod stack startup, real Redis/ML connectivity, nginx-routed browser flow, 429/metrics/adaptive live smoke, two-backend shared Redis state.
- **Blocked:** all Docker runtime smoke checks because Docker daemon unavailable; public deployment pending approval and managed infra.

**Phase 6A stop point:** implementation/reuse and feasible verification complete; container runtime smoke and public deployment remain blocked/pending approval.=