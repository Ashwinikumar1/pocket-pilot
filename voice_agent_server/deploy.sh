#!/usr/bin/env bash
# Deploys the Pocket Pilot voice server to Cloud Run (private, with OpenTelemetry).
# Settings come from .env (see .env.example). Normally run via ../scripts/deploy_cloud.sh,
# which creates the device-token secret first.
set -euo pipefail
cd "$(dirname "$0")"

[[ -f .env ]] || { echo "Missing .env - run ../scripts/make_env.sh first"; exit 1; }
set -a; source .env; set +a

PROJECT="$GOOGLE_CLOUD_PROJECT"
REGION="${CLOUD_RUN_REGION:-us-central1}"
SERVICE="${CLOUD_RUN_SERVICE:-pocket-pilot}"
SA_NAME="${CLOUD_RUN_SERVICE_ACCOUNT:-pocket-pilot}"
SA="${SA_NAME}@${PROJECT}.iam.gserviceaccount.com"
[[ -n "${PHONE_LINK_TOKEN_SECRET:-}" ]] || { echo "Set PHONE_LINK_TOKEN_SECRET (deploy_cloud.sh does this)"; exit 1; }

echo "== APIs"
gcloud services enable run.googleapis.com cloudbuild.googleapis.com artifactregistry.googleapis.com \
  aiplatform.googleapis.com storage.googleapis.com secretmanager.googleapis.com \
  cloudtrace.googleapis.com telemetry.googleapis.com monitoring.googleapis.com logging.googleapis.com \
  --project "$PROJECT"

echo "== Service account (least privilege)"
gcloud iam service-accounts describe "$SA" --project "$PROJECT" >/dev/null 2>&1 || \
  gcloud iam service-accounts create "$SA_NAME" --project "$PROJECT" --display-name "Pocket Pilot voice server"

# A new service account takes a few seconds to propagate in IAM: retry grants.
retry() { for i in 1 2 3 4 5 6; do "$@" >/dev/null 2>&1 && return 0; sleep 10; done; "$@"; }
for role in roles/aiplatform.user roles/serviceusage.serviceUsageConsumer \
            roles/telemetry.tracesWriter roles/telemetry.metricsWriter roles/telemetry.logsWriter \
            roles/cloudtrace.agent roles/monitoring.metricWriter roles/logging.logWriter; do
  retry gcloud projects add-iam-policy-binding "$PROJECT" --member "serviceAccount:$SA" \
    --role "$role" --condition None --quiet
done
if [[ -n "${GCS_BUCKET:-}" ]]; then
  retry gcloud storage buckets add-iam-policy-binding "gs://$GCS_BUCKET" \
    --member "serviceAccount:$SA" --role roles/storage.objectCreator --quiet
fi
# The device token is mounted from Secret Manager as an env var; only this SA can read it.
retry gcloud secrets add-iam-policy-binding "$PHONE_LINK_TOKEN_SECRET" --project "$PROJECT" \
  --member "serviceAccount:$SA" --role roles/secretmanager.secretAccessor --quiet

# App settings passed to the container. HOST/PORT are set by the image; OTel is on in production.
ENV_VARS=(
  "GOOGLE_GENAI_USE_VERTEXAI=True"
  "GOOGLE_CLOUD_PROJECT=$PROJECT"
  "GOOGLE_CLOUD_LOCATION=${GOOGLE_CLOUD_LOCATION:-us-central1}"
  "VOICE_AGENT_MODEL=${VOICE_AGENT_MODEL:-gemini-3.8-live}"
  "VOICE_NAME=${VOICE_NAME:-Kore}"
  "LANGUAGE_CODE=${LANGUAGE_CODE:-}"
  "TRANSCRIPTION_LANGUAGE_CODES=${TRANSCRIPTION_LANGUAGE_CODES:-en-US}"
  "DEFAULT_TIMEZONE=${DEFAULT_TIMEZONE:-UTC}"
  "GCS_BUCKET=${GCS_BUCKET:-}"
  "ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS=false"
  "OTEL_TO_CLOUD=true"
  "OTEL_SERVICE_NAME=${OTEL_SERVICE_NAME:-pocket-pilot}"
  "PHONE_BLOCKED_APPS=${PHONE_BLOCKED_APPS:-}"
  "PHONE_MAX_ACTIONS_PER_CALL=${PHONE_MAX_ACTIONS_PER_CALL:-80}"
)
ENV_ARG="^@^$(IFS=@; echo "${ENV_VARS[*]}")"   # '@' delimiter: values may contain commas

echo "== Deploy $SERVICE ($REGION)"
# Private by default: Cloud Run IAM rejects callers without a Google identity before
# the app runs; the app then checks the device token (two independent checks).
# Voice needs long WebSockets (--timeout 3600), session affinity, and CPU kept
# allocated so audio streaming and telemetry export run between requests.
gcloud run deploy "$SERVICE" \
  --project "$PROJECT" --region "$REGION" --source . \
  --service-account "$SA" \
  --no-allow-unauthenticated \
  --timeout 3600 --session-affinity --no-cpu-throttling \
  --cpu 2 --memory 1Gi --concurrency 20 \
  --min-instances "${CLOUD_RUN_MIN_INSTANCES:-0}" --max-instances "${CLOUD_RUN_MAX_INSTANCES:-1}" \
  --set-env-vars "$ENV_ARG" \
  --set-secrets "PHONE_LINK_TOKEN=${PHONE_LINK_TOKEN_SECRET}:latest"

URL="$(gcloud run services describe "$SERVICE" --project "$PROJECT" --region "$REGION" --format='value(status.url)')"
echo
echo "Pocket Pilot app URL: ${URL/https:/wss:}/phone   (health: $URL/healthz)"
echo "Pair the phone:       ../scripts/pair_phone.sh cloud"
