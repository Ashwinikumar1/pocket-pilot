#!/usr/bin/env bash
# Puts the cloud URL + device token into the Pocket Pilot app (debug build) over adb,
# without printing the token. The app must be installed and opened once.
#   ./scripts/pair_phone.sh cloud     -> Cloud Run URL, token from Secret Manager
#   ./scripts/pair_phone.sh local     -> ws://127.0.0.1:8081/phone via adb reverse, token from local .env
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
MODE="${1:-cloud}"
PKG=dev.mobilecontrol.agent
ADB=(adb); [ -n "${ANDROID_SERIAL:-}" ] && ADB=(adb -s "$ANDROID_SERIAL")
ENV_FILE="$ROOT/voice_agent_server/.env"
# Setting from the shell first, then .env, then the default.
setting() { local v="${!1:-}"; [ -n "$v" ] || v="$(grep "^$1=" "$ENV_FILE" 2>/dev/null | cut -d= -f2- || true)"; echo "${v:-$2}"; }

if [ "$MODE" = local ]; then
  URL="ws://127.0.0.1:8081/phone"
  TOKEN="$(setting PHONE_LINK_TOKEN "")"
  "${ADB[@]}" reverse tcp:8081 tcp:8081 >/dev/null
else
  PROJECT="$(setting GOOGLE_CLOUD_PROJECT "")"
  SERVICE="$(setting CLOUD_RUN_SERVICE pocket-pilot)"
  REGION="$(setting CLOUD_RUN_REGION us-central1)"
  HTTPS_URL="$(gcloud run services describe "$SERVICE" --project "$PROJECT" --region "$REGION" --format='value(status.url)')"
  [ -n "$HTTPS_URL" ] || { echo "Cloud Run service $SERVICE not found in $REGION (run ./scripts/deploy_cloud.sh)"; exit 1; }
  URL="wss://${HTTPS_URL#https://}/phone"
  TOKEN="$(gcloud secrets versions access latest --secret "$(setting PHONE_LINK_TOKEN_SECRET pocket-pilot-device-token)" --project "$PROJECT")"
  # The service is private (Cloud Run IAM, no public access). Your own short-lived Google ID
  # token (~1 h) lets the phone through; re-run this script when it expires.
  IDTOKEN="$(gcloud auth print-identity-token)"
fi
IDTOKEN="${IDTOKEN:-}"
[ ${#TOKEN} -ge 32 ] || { echo "token missing"; exit 1; }

# Write the app's private files/cloud.json (re-read on every use: no app restart needed).
TMP="$(mktemp)"; trap 'rm -f "$TMP"' EXIT
URL="$URL" TOKEN="$TOKEN" IDTOKEN="$IDTOKEN" python3 -c '
import json, os, sys
json.dump({"cloud_url": os.environ["URL"], "device_token": os.environ["TOKEN"],
           "cloud_id_token": os.environ["IDTOKEN"]}, open(sys.argv[1], "w"))' "$TMP"
"${ADB[@]}" push "$TMP" /data/local/tmp/pa.json >/dev/null
"${ADB[@]}" shell "run-as $PKG sh -c 'mkdir -p files && cat /data/local/tmp/pa.json > files/cloud.json'; rm -f /data/local/tmp/pa.json"
"${ADB[@]}" shell am start -n $PKG/.MainActivity >/dev/null
echo "Paired ($MODE): $URL"
