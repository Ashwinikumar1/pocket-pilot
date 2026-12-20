#!/usr/bin/env bash
# Deploys the Pocket Pilot voice server to Cloud Run (private; scales to zero when idle).
# Creates the device-token secret in Secret Manager if missing (generated here and piped
# straight in, never printed), then runs voice_agent_server/deploy.sh.
#   ./scripts/deploy_cloud.sh
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
ENV_FILE="$ROOT/voice_agent_server/.env"
# Setting from the shell first, then .env, then the default.
setting() { local v="${!1:-}"; [ -n "$v" ] || v="$(grep "^$1=" "$ENV_FILE" 2>/dev/null | cut -d= -f2- || true)"; echo "${v:-$2}"; }

export CLOUD_RUN_REGION="$(setting CLOUD_RUN_REGION us-central1)"
export CLOUD_RUN_SERVICE="$(setting CLOUD_RUN_SERVICE pocket-pilot)"
export CLOUD_RUN_SERVICE_ACCOUNT="$(setting CLOUD_RUN_SERVICE_ACCOUNT pocket-pilot)"
export CLOUD_RUN_MIN_INSTANCES="$(setting CLOUD_RUN_MIN_INSTANCES 0)"   # free when idle; ~5-10 s cold start
export CLOUD_RUN_MAX_INSTANCES="$(setting CLOUD_RUN_MAX_INSTANCES 1)"   # sessions are in memory
export PHONE_LINK_TOKEN_SECRET="$(setting PHONE_LINK_TOKEN_SECRET pocket-pilot-device-token)"

gcloud auth print-access-token >/dev/null 2>&1 || { echo "Run: gcloud auth login"; exit 1; }
PROJECT="$(setting GOOGLE_CLOUD_PROJECT "")"
[ -n "$PROJECT" ] || { echo "Set GOOGLE_CLOUD_PROJECT (or run ./scripts/make_env.sh first)"; exit 1; }
gcloud services enable secretmanager.googleapis.com --project "$PROJECT"

if ! gcloud secrets describe "$PHONE_LINK_TOKEN_SECRET" --project "$PROJECT" >/dev/null 2>&1; then
  python3 -c 'import secrets,sys; sys.stdout.write(secrets.token_urlsafe(48))' \
    | gcloud secrets create "$PHONE_LINK_TOKEN_SECRET" --project "$PROJECT" \
        --replication-policy=automatic --data-file=- >/dev/null
  echo "created secret $PHONE_LINK_TOKEN_SECRET"
fi

(cd "$ROOT/voice_agent_server" && ./deploy.sh)
