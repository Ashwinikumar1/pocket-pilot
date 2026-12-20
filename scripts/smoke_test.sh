#!/usr/bin/env bash
# Smoke test for the phone's MCP server. Needs: adb, curl. (jq optional, for pretty output.)
#
#   export MCP_TOKEN='<token from the Pocket Pilot app>'
#   ./scripts/smoke_test.sh
#
set -euo pipefail

PORT="${PORT:-8080}"
URL="http://localhost:${PORT}/mcp"

if [[ -z "${MCP_TOKEN:-}" ]]; then
  echo "Set MCP_TOKEN to the token shown in the Pocket Pilot app (section 3)." >&2
  exit 1
fi

echo "→ Forwarding localhost:${PORT} to the phone"
adb forward "tcp:${PORT}" "tcp:${PORT}"

pretty() { if command -v jq >/dev/null; then jq .; else cat; echo; fi; }

rpc() {
  curl -sS --fail-with-body "$URL" \
    -H "Authorization: Bearer ${MCP_TOKEN}" \
    -H 'Content-Type: application/json' \
    -H 'Accept: application/json, text/event-stream' \
    -d "$1"
}

echo "→ initialize"
rpc '{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"smoke-test","version":"0"}}}' | pretty

echo "→ tools/list (names)"
if command -v jq >/dev/null; then
  rpc '{"jsonrpc":"2.0","id":2,"method":"tools/list"}' | jq -r '.result.tools[].name'
else
  rpc '{"jsonrpc":"2.0","id":2,"method":"tools/list"}'; echo
fi

echo "→ get_screen"
if command -v jq >/dev/null; then
  rpc '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_screen","arguments":{"max_elements":40}}}' \
    | jq -r '.result.content[0].text'
else
  rpc '{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"get_screen","arguments":{"max_elements":40}}}'; echo
fi

echo "→ auth check (expect 401)"
curl -s -o /dev/null -w '%{http_code}\n' "$URL" -H 'Content-Type: application/json' -d '{}'
