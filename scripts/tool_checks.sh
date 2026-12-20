#!/usr/bin/env bash
# End-to-end tool checks against a phone/emulator running Pocket Pilot.
#   export MCP_TOKEN='<token>'; ./scripts/tool_checks.sh
set -uo pipefail
URL="http://localhost:${PORT:-8080}/mcp"
: "${MCP_TOKEN:?Set MCP_TOKEN}"
adb forward "tcp:${PORT:-8080}" "tcp:${PORT:-8080}" >/dev/null

id=100
call() { # call <tool> <json-args>
  id=$((id+1))
  curl -sS "$URL" -H "Authorization: Bearer ${MCP_TOKEN}" -H 'Content-Type: application/json' \
    -d "{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":\"tools/call\",\"params\":{\"name\":\"$1\",\"arguments\":$2}}"
}
text() { jq -r '.result.content[] | select(.type=="text") | .text'; }
step() { echo; echo "━━ $*"; }
# find_index <screen-text> <regex>: first element index whose line matches
find_index() { grep -iE "$2" <<<"$1" | head -1 | sed -E 's/^\[([0-9]+)\].*/\1/'; }

step "list_apps (query=set)";            call list_apps '{"query":"set"}' | text
step "open_app Settings";                call open_app '{"name":"Settings"}' | text
call wait '{"ms":1500}' >/dev/null
step "get_screen (Settings)";            S=$(call get_screen '{"max_elements":40}' | text); echo "$S" | head -20

IDX=$(find_index "$S" "\"search settings\"")
step "tap_element search [$IDX]";        call tap_element "{\"index\":${IDX:-1}}" | text
call wait '{"ms":1200}' >/dev/null
step "type_text 'wifi'";                 call type_text '{"text":"wifi"}' | text
call wait '{"ms":1500}' >/dev/null
step "get_screen (search results)";      call get_screen '{"max_elements":25}' | text | head -15

step "press_key back x2";                call press_key '{"key":"back"}' | text; call press_key '{"key":"back"}' | text
call wait '{"ms":800}' >/dev/null
step "scroll down (Settings list)";      call scroll '{"direction":"down"}' | text
call wait '{"ms":800}' >/dev/null
call get_screen '{"max_elements":20}' | text | head -8

step "press_key home";                   call press_key '{"key":"home"}' | text
step "swipe up (app drawer)";            call swipe '{"x1":540,"y1":2000,"x2":540,"y2":700,"duration_ms":300}' | text
call wait '{"ms":800}' >/dev/null
call get_screen '{"max_elements":20}' | text | head -6
call press_key '{"key":"home"}' >/dev/null

step "open_url https://example.com";     call open_url '{"url":"https://example.com"}' | text
call wait '{"ms":2500}' >/dev/null
call get_screen '{"max_elements":20}' | text | head -6

step "take_screenshot";
call take_screenshot '{}' | jq -r '.result.content[] | if .type=="image" then "image/jpeg, \(.data|length) base64 chars" else .text end'
call press_key '{"key":"home"}' >/dev/null

step "ERROR: tap_element 999 (expect isError)"; call tap_element '{"index":999}' | jq -c '{isError:.result.isError, msg:.result.content[0].text}'
step "ERROR: open_url file:// (expect isError)"; call open_url '{"url":"file:///sdcard"}' | jq -c '{isError:.result.isError, msg:.result.content[0].text}'
step "ERROR: tap off-screen (expect isError)";   call tap '{"x":5000,"y":10}' | jq -c '{isError:.result.isError, msg:.result.content[0].text}'
step "ERROR: unknown tool (expect -32602)";       call no_such_tool '{}' | jq -c '.error'

step "SECURITY: wrong token (expect 401)"
curl -s -o /dev/null -w '%{http_code}\n' "$URL" -H 'Authorization: Bearer wrong' -H 'Content-Type: application/json' -d '{}'
step "SECURITY: web Origin (expect 403)"
curl -s -o /dev/null -w '%{http_code}\n' "$URL" -H 'Origin: https://evil.example' -H "Authorization: Bearer ${MCP_TOKEN}" -H 'Content-Type: application/json' -d '{}'
step "SECURITY: GET (expect 405)"
curl -s -o /dev/null -w '%{http_code}\n' "$URL"
