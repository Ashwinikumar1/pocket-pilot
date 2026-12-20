# voice_agent_server: the brain

A single `websockets` server (Cloud Run or local) that turns each phone connection into a bidirectional **ADK `run_live()`** session on **Gemini Live**, running the Pocket Pilot agent.

| Route | What it does |
|---|---|
| `wss://HOST/phone` | The Pocket Pilot app connects here. Mic audio up, speaker audio down, and MCP tool calls, all on one socket. Device-token auth, fail closed ([`channels/phone_link.py`](channels/phone_link.py)) |
| `GET /healthz` | Liveness only (no auth, no data). Everything else → 404 |

## Layout

| Path | What |
|---|---|
| [`phone_assistant/agent.py`](phone_assistant/agent.py) | The agent: Gemini Live model, tool allowlist, safety callback |
| [`phone_assistant/prompt.py`](phone_assistant/prompt.py) | System prompt: act-and-verify loop, screenshots when unsure, outcome verification, safety rules |
| [`phone_assistant/safety.py`](phone_assistant/safety.py) | Code-enforced guardrails: blocked apps (payments, banking, passwords), per-session action cap |
| [`phone_assistant/phone_link_tools.py`](phone_assistant/phone_link_tools.py) | MCP over the phone's own socket; screenshots forwarded to Gemini as image frames |
| [`channels/phone_link.py`](channels/phone_link.py) | The `/phone` wire protocol: handshake, untrusted-input validation, audio, barge-in |
| [`streaming_core/`](streaming_core) | Real-time voice engine: `RunConfig` (barge-in, transcription, session resumption, context compression), ADK event loop, per-turn spans, time-to-first-audio metric, transcripts |
| [`server.py`](server.py) | Entry point: env, OpenTelemetry, routing and auth in `process_request`, one ADK session per WebSocket |

## Run locally

```bash
uv sync
../scripts/dev_up.sh      # writes .env, starts this server on 127.0.0.1:8081, pairs the phone over adb
../scripts/dev_down.sh
```

## Tests

```bash
uv run pytest -q
```

| Test | Covers |
|---|---|
| `test_phone_agent.py` | Prompt rules (no ADK placeholders, safety, outcome verification), blocked apps, action cap, tool allowlist, screenshots as image frames |
| `test_phone_link.py` | `/phone` end to end with a fake phone: auth (and fail closed when unconfigured), audio both ways, MCP calls on the same socket |

## Deploy

```bash
../scripts/deploy_cloud.sh   # creates the device-token secret if missing, then runs ./deploy.sh
```

Private by default (`--no-allow-unauthenticated`): Cloud Run IAM checks a Google identity before the app checks the device token. Voice needs `--timeout 3600` (long WebSockets), `--session-affinity` and `--no-cpu-throttling`. The token is mounted from Secret Manager, never baked into the image.
