#!/usr/bin/env bash
# Creates voice_agent_server/.env for local development.
# The device token is generated here and written straight to the file (chmod 600);
# nothing is printed. Re-running rotates the token (re-pair with pair_phone.sh local).
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"

DEVICE_TOKEN=$(python3 -c 'import secrets; print(secrets.token_urlsafe(48))')
PROJECT="${GOOGLE_CLOUD_PROJECT:-$(gcloud config get-value project 2>/dev/null || true)}"
TZ_NAME="${DEFAULT_TIMEZONE:-$(readlink /etc/localtime 2>/dev/null | sed 's|.*zoneinfo/||')}"
TZ_NAME="${TZ_NAME:-UTC}"

umask 077
cat > "$ROOT/voice_agent_server/.env" <<EOF
GOOGLE_GENAI_USE_VERTEXAI=True
GOOGLE_CLOUD_PROJECT=${PROJECT}
GOOGLE_CLOUD_LOCATION=${GOOGLE_CLOUD_LOCATION:-us-central1}
VOICE_AGENT_MODEL=${VOICE_AGENT_MODEL:-gemini-3.8-live}
VOICE_NAME=Kore
LANGUAGE_CODE=en-US
TRANSCRIPTION_LANGUAGE_CODES=en-US
DEFAULT_TIMEZONE=${TZ_NAME}
OTEL_TO_CLOUD=false
ADK_CAPTURE_MESSAGE_CONTENT_IN_SPANS=false
HOST=127.0.0.1
PORT=8081
PHONE_LINK_TOKEN=${DEVICE_TOKEN}
EOF
chmod 600 "$ROOT/voice_agent_server/.env"
echo "Wrote voice_agent_server/.env (project=${PROJECT:-unset})"
