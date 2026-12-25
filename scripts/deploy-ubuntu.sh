#!/usr/bin/env bash
set -euo pipefail

# Safe Ubuntu VM deployment for the adaptive-rate-limiter.
# - Does NOT print secrets. - Fails on missing/invalid required config.
# Usage:
#   ./scripts/deploy-ubuntu.sh                # build+start local prod stack (loopback frontend)
#   ./scripts/deploy-ubuntu.sh --public       # also start Caddy HTTPS (requires APP_DOMAIN DNS)
#   ./scripts/deploy-ubuntu.sh --no-build     # skip image build/pull
#   ./scripts/deploy-ubuntu.sh --smoke        # run smoke test after startup (local mode only)

PUBLIC=0
DO_BUILD=1
RUN_SMOKE=0
for arg in "$@"; do
  case "$arg" in
    --public) PUBLIC=1 ;;
    --no-build) DO_BUILD=0 ;;
    --smoke) RUN_SMOKE=1 ;;
    -h|--help)
      sed -n '1,40p' "$0"; exit 0 ;;
    *) echo "Unknown argument: $arg" >&2; exit 2 ;;
  esac
done

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

log() { printf '[deploy] %s\n' "$*"; }
fail() { printf '[deploy] ERROR: %s\n' "$*" >&2; exit 1; }

command -v docker >/dev/null 2>&1 || fail "Docker is not installed. Install Docker Engine first."
docker info >/dev/null 2>&1 || fail "Docker daemon is not running or current user lacks access."
docker compose version >/dev/null 2>&1 || fail "Docker Compose v2 plugin is required (docker compose)."

[ -f .env ] || fail ".env not found. Copy .env.example to .env and set required values (do not commit .env)."

get_env() {
  local name="$1"
  local line value
  line=$(grep -E "^${name}=" .env | tail -n 1 || true)
  value="${line#*=}"
  if [[ "$value" == \"*\" && "$value" == *\" ]]; then value="${value:1:${#value}-2}"; fi
  if [[ "$value" == \'*\' && "$value" == *\' ]]; then value="${value:1:${#value}-2}"; fi
  printf '%s' "$value"
}

require_nonplaceholder() {
  local name="$1" value="$2"
  [ -n "$value" ] || fail "$name is required in .env"
  [[ "$value" != *"<"*">"* ]] || fail "$name still contains a placeholder value in .env"
}

APP_SECRETS_KEY="$(get_env APP_SECRETS_KEY)"
REDIS_PASSWORD="$(get_env REDIS_PASSWORD)"
SMOKE_API_KEY="$(get_env SMOKE_API_KEY)"
SHARED_SMOKE_API_KEY="$(get_env SHARED_SMOKE_API_KEY)"
MANAGEMENT_API_KEY="$(get_env MANAGEMENT_API_KEY)"
FRONTEND_PORT="$(get_env FRONTEND_PORT)"
APP_DOMAIN="$(get_env APP_DOMAIN)"
VITE_API_BASE_URL="$(get_env VITE_API_BASE_URL)"

require_nonplaceholder APP_SECRETS_KEY "$APP_SECRETS_KEY"
require_nonplaceholder REDIS_PASSWORD "$REDIS_PASSWORD"
require_nonplaceholder SMOKE_API_KEY "$SMOKE_API_KEY"
require_nonplaceholder SHARED_SMOKE_API_KEY "$SHARED_SMOKE_API_KEY"
require_nonplaceholder MANAGEMENT_API_KEY "$MANAGEMENT_API_KEY"

if ! APP_SECRETS_KEY_LEN=$(printf '%s' "$APP_SECRETS_KEY" | base64 -d 2>/dev/null | wc -c | tr -d ' '); then
  fail "APP_SECRETS_KEY is not valid base64. Generate: openssl rand -base64 32"
fi
case "$APP_SECRETS_KEY_LEN" in
  16|24|32) ;;
  *) fail "APP_SECRETS_KEY must decode to 16, 24, or 32 bytes (got $APP_SECRETS_KEY_LEN). Generate: openssl rand -base64 32" ;;
esac

if [ "${#REDIS_PASSWORD}" -lt 16 ]; then
  fail "REDIS_PASSWORD is too short (min 16 chars). Generate: openssl rand -base64 24"
fi
if [ "${#MANAGEMENT_API_KEY}" -lt 16 ]; then
  fail "MANAGEMENT_API_KEY is too short (min 16 chars). Generate: openssl rand -base64 32"
fi

if [ -n "$VITE_API_BASE_URL" ]; then
  fail "VITE_API_BASE_URL must be empty for same-origin /api,/ml/health,/readyz proxying."
fi
if [ -n "$FRONTEND_PORT" ] && ! [[ "$FRONTEND_PORT" =~ ^[0-9]+$ ]]; then
  fail "FRONTEND_PORT must be a numeric port."
fi

COMPOSE_FILES=(-f docker-compose.yml)
PROFILE_ARGS=()
if [ "$PUBLIC" -eq 1 ]; then
  require_nonplaceholder APP_DOMAIN "$APP_DOMAIN"
  [[ "$APP_DOMAIN" != "localhost" ]] || fail "APP_DOMAIN must be a real public DNS name for HTTPS issuance."
  COMPOSE_FILES+=(-f docker-compose.prod.yml)
  PROFILE_ARGS+=(--profile public)
  log "Public HTTPS mode enabled (domain configured; value not printed)."
else
  log "Local/loopback mode (no public Caddy). Use --public on a DNS-configured VM."
fi

log "Validating compose configuration..."
docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" config --quiet

if [ "$DO_BUILD" -eq 1 ]; then
  log "Building images..."
  docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" build
fi

log "Starting stack..."
docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" up -d

HEALTH_SERVICES=(redis ml backend frontend)
if [ "$PUBLIC" -eq 1 ]; then
  HEALTH_SERVICES+=(caddy)
fi
log "Waiting for core services to become healthy..."
for svc in "${HEALTH_SERVICES[@]}"; do
  deadline=$((SECONDS+300))
  while [ $SECONDS -lt $deadline ]; do
    cid=$(docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" ps -q "$svc" 2>/dev/null || true)
    if [ -n "$cid" ]; then
      status=$(docker inspect --format='{{if .State.Health}}{{.State.Health.Status}}{{else}}{{.State.Status}}{{end}}' "$cid" 2>/dev/null || true)
      if [ "$status" = "healthy" ] || [ "$status" = "running" ]; then
        log "  $svc: $status"
        break
      fi
    fi
    sleep 3
    if [ $SECONDS -ge $deadline ]; then
      docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" ps || true
      fail "Timed out waiting for $svc to become healthy."
    fi
  done
done

PORT="${FRONTEND_PORT:-8080}"
BASE="http://127.0.0.1:${PORT}"
log "Running local health checks via $BASE ..."
curl -fsS "$BASE/livez" >/dev/null || fail "Frontend /livez check failed."
curl -fsS "$BASE/readyz" >/dev/null || fail "Backend /readyz check failed (deps not ready)."
curl -fsS "$BASE/api/health" >/dev/null || fail "Backend /api/health check failed."
curl -fsS "$BASE/ml/health" >/dev/null || fail "ML /ml/health check failed."
log "Local health checks passed."

if [ "$PUBLIC" -eq 1 ]; then
  log "Running public HTTPS health checks..."
  for path in livez readyz api/health ml/health; do
    curl -fsS "https://${APP_DOMAIN}/${path}" >/dev/null || fail "Public /${path} check failed."
  done
  log "Public HTTPS health checks passed."
fi

if [ "$RUN_SMOKE" -eq 1 ]; then
  if [ "$PUBLIC" -eq 1 ]; then
    log "Skipping PowerShell smoke test in public mode; it is a local-only harness. Public HTTPS checks already ran."
  elif command -v pwsh >/dev/null 2>&1; then
    log "Running smoke-test.ps1..."
    SMOKE_SKIP_COMPOSE_UP=1 COMPOSE_FILE=docker-compose.yml \
      SMOKE_API_KEY="$SMOKE_API_KEY" SHARED_SMOKE_API_KEY="$SHARED_SMOKE_API_KEY" FRONTEND_PORT="$PORT" \
      pwsh -NoProfile -File ./scripts/smoke-test.ps1 -FrontendPort "$PORT"
  else
    log "pwsh not installed; skipping PowerShell smoke test. Install PowerShell or run it from Windows."
  fi
fi

log "Service status:"
docker compose "${COMPOSE_FILES[@]}" "${PROFILE_ARGS[@]}" ps

if [ "$PUBLIC" -eq 1 ]; then
  log "Public URL (after DNS + certificate issuance): https://${APP_DOMAIN}/"
else
  log "Local URL: http://127.0.0.1:${PORT}/"
fi
log "Deployment completed."
