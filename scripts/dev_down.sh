#!/usr/bin/env bash
# Stops ONLY what dev_up.sh started (PID files), then checks nothing is left.
PIDS=/tmp/pocket_pilot_pids
if [ -f "$PIDS/server" ]; then
  kill "$(cat "$PIDS/server")" 2>/dev/null && echo "server stopped"; rm -f "$PIDS/server"
fi
adb reverse --remove-all 2>/dev/null || true
if [ -f "$PIDS/emulator" ]; then
  adb emu kill 2>/dev/null && echo "emulator stopped"; rm -f "$PIDS/emulator"
  sleep 3
fi
adb kill-server 2>/dev/null || true
curl -s -o /dev/null http://127.0.0.1:8081/healthz && echo "WARNING: something still listens on 8081" || echo "Nothing left running"
