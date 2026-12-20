#!/usr/bin/env bash
# Local development: voice server on this laptop, phone (or emulator) connected over adb.
#   ./scripts/dev_up.sh          # then open Pocket Pilot on the device and tap the mic
#   ./scripts/dev_down.sh        # stops only what this script started
# With no device connected, it boots the emulator named by $AVD.
# Logs: /tmp/pocket_pilot_*.log
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
AVD="${AVD:-agent_pixel}"   # any emulator you created in Android Studio (Device Manager)
PIDS=/tmp/pocket_pilot_pids; mkdir -p "$PIDS"

if ! adb devices | grep -q -E "device$"; then
  echo "No device connected: starting emulator $AVD..."
  nohup "$SDK/emulator/emulator" -avd "$AVD" -no-snapshot-save -no-boot-anim \
    > /tmp/pocket_pilot_emulator.log 2>&1 &
  echo $! > "$PIDS/emulator"
  adb wait-for-device
  until [ "$(adb shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do sleep 2; done
  # Our own throwaway emulator: switch phone control on directly.
  adb shell settings put secure enabled_accessibility_services \
    dev.mobilecontrol.agent/dev.mobilecontrol.agent.control.PhoneControlService
  adb shell settings put secure accessibility_enabled 1
fi
echo "Device ready"

[ -f "$ROOT/voice_agent_server/.env" ] || "$ROOT/scripts/make_env.sh"
gcloud auth application-default print-access-token >/dev/null 2>&1 \
  || { echo "Run: gcloud auth application-default login"; exit 1; }

(cd "$ROOT/voice_agent_server" && nohup .venv/bin/python server.py > /tmp/pocket_pilot_server.log 2>&1 & echo $! > "$PIDS/server")
until curl -s -o /dev/null http://127.0.0.1:8081/healthz; do sleep 1; done

"$ROOT/scripts/pair_phone.sh" local
echo "Ready: open Pocket Pilot on the device and tap the mic."
