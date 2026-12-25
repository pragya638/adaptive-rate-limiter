#!/usr/bin/env bash
set -euo pipefail
# Backs up H2 (backend-data) and Redis (redis-data) Docker volumes.
# Usage: ./scripts/backup-volumes.sh [output-dir]
# Restores are manual (see README). No secrets are printed.

OUT_DIR="${1:-./backups}"
TS="$(date -u +%Y%m%dT%H%M%SZ)"
mkdir -p "$OUT_DIR"

PROJECT="${COMPOSE_PROJECT_NAME:-adaptive-rate-limiter}"
BACKEND_VOL="${PROJECT}_backend-data"
REDIS_VOL="${PROJECT}_redis-data"

backup_vol() {
  local vol="$1" name="$2"
  if ! docker volume inspect "$vol" >/dev/null 2>&1; then
    echo "[backup] SKIP: volume $vol not found" >&2
    return 0
  fi
  local out="$OUT_DIR/${name}-${TS}.tar.gz"
  docker run --rm -v "${vol}:/data:ro" -v "$(cd "$OUT_DIR" && pwd):/backup" alpine \
    sh -c "tar -czf /backup/$(basename "$out") -C /data ."
  echo "[backup] wrote $out"
}

backup_vol "$BACKEND_VOL" "backend-data"
backup_vol "$REDIS_VOL" "redis-data"
echo "[backup] done. Store backups securely; they may contain application data."
