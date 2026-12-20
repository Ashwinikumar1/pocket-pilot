"""/phone channel: the Pocket Pilot app's own connection (mic + speaker + MCP, one socket).

Wire protocol (phone = client, this server = Cloud Run):

  phone -> server   text  {"type":"hello","device":"android","timezone":"Europe/Berlin"}  (first)
                    bin   PCM16 mono 16 kHz mic audio (any chunk size up to 64 KB)
                    text  {"type":"mcp","msg":{JSON-RPC response}}   answers to tool calls
                    text  {"type":"text","text":"..."}               typed input (optional)
                    text  {"type":"bye"}                             user ended the session
  server -> phone   text  {"type":"mcp","msg":{JSON-RPC request}}    initialize, tools/list, tools/call
                    bin   PCM16 mono 24 kHz agent audio
                    text  {"type":"ready"} | {"type":"interrupted"} (flush playback)
                          | {"type":"transcript","role","text"} | {"type":"tool","name"}

Auth: Bearer device token (PHONE_LINK_TOKEN, >= 32 chars) checked in server.process_request
before the WebSocket opens. Everything the phone sends is untrusted and validated here.
"""

import asyncio
import hmac
import json
import os
import re
import uuid

from websockets.exceptions import ConnectionClosed

from streaming_core import CallInfo, logger

PATH = "/phone"
MIN_TOKEN_LEN = 32
SETUP_TIMEOUT_S = 10
MAX_AUDIO_CHUNK = 64 * 1024
MAX_TEXT_LEN = 2000
KICKSTART_TEXT = os.getenv("PHONE_KICKSTART_TEXT", "Hello")
_TZ_RE = re.compile(r"^[A-Za-z_]+(/[A-Za-z_+\-]+){0,2}$")
_DEVICE_RE = re.compile(r"^[A-Za-z0-9_\-]{1,32}$")
_TOKEN = os.getenv("PHONE_LINK_TOKEN", "").strip()
if _TOKEN and len(_TOKEN) < MIN_TOKEN_LEN:
  logger.error("PHONE_LINK_TOKEN shorter than %d chars: /phone connections will be rejected", MIN_TOKEN_LEN)


def is_phone_path(path: str) -> bool:
  return path == PATH


def authorized(headers) -> bool:
  """Constant-time Bearer check. Unconfigured or short token -> always False (fail closed)."""
  if len(_TOKEN) < MIN_TOKEN_LEN:
    return False
  scheme, _, token = (headers.get("Authorization") or "").partition(" ")
  return scheme.lower() == "bearer" and hmac.compare_digest(token.strip().encode(), _TOKEN.encode())


async def handle(websocket, start_call, make_link, allowed_tools):
  lock = asyncio.Lock()

  async def send(obj):
    async with lock:
      await websocket.send(json.dumps(obj) if isinstance(obj, dict) else obj)

  # 1. hello
  try:
    hello = json.loads(await asyncio.wait_for(websocket.recv(), SETUP_TIMEOUT_S))
    if not isinstance(hello, dict) or hello.get("type") != "hello":
      raise ValueError("expected hello")
  except (TimeoutError, ValueError, ConnectionClosed, json.JSONDecodeError) as e:
    logger.warning("phone link: setup failed (%s)", type(e).__name__)
    await websocket.close(1008, "setup failed")
    return
  device = str(hello.get("device", "phone"))
  device = device if _DEVICE_RE.fullmatch(device) else "phone"
  tz = str(hello.get("timezone", ""))
  info = CallInfo(user_id=device, conversation_id=str(uuid.uuid4()), channel="phone",
                  timezone=tz if _TZ_RE.fullmatch(tz) else None)

  link = make_link(send)
  state = {"call": None}

  # 2. reader: MCP replies (needed before the call starts), mic audio, text, bye
  async def reader() -> str:
    async for raw in websocket:
      call = state["call"]
      if isinstance(raw, bytes):
        if call and 0 < len(raw) <= MAX_AUDIO_CHUNK and len(raw) % 2 == 0:
          call.send_audio(raw)
        continue
      try:
        msg = json.loads(raw)
      except json.JSONDecodeError:
        continue
      if not isinstance(msg, dict):
        continue
      kind = msg.get("type")
      if kind == "mcp" and isinstance(msg.get("msg"), dict):
        link.on_message(msg["msg"])
      elif kind == "text" and call and isinstance(msg.get("text"), str) and msg["text"].strip():
        call.send_text(msg["text"][:MAX_TEXT_LEN])
      elif kind == "bye":
        return "bye"
    return "closed"

  read_task = asyncio.create_task(reader())
  call = None
  try:
    await link.initialize(allowed_tools)
    logger.info("phone link: %s connected, %d tools", device, len(link.tools))
    call = await start_call(info, link)
    state["call"] = call
    call.send_text(KICKSTART_TEXT)
    await send({"type": "ready"})

    async def emit(kind, **data):
      if kind == "audio":
        await send(data["data"])                       # PCM16 24 kHz, binary frame
      elif kind == "interrupted":
        await send({"type": "interrupted"})
      elif kind == "transcript" and not data.get("partial"):
        await send({"type": "transcript", "role": data.get("role"), "text": data.get("text", "")})
      elif kind == "tool_call":
        await send({"type": "tool", "name": data.get("name")})

    run_task = asyncio.create_task(call.run(emit))
    done, _ = await asyncio.wait({read_task, run_task}, return_when=asyncio.FIRST_COMPLETED)
    for t in done:
      if t.exception() and not isinstance(t.exception(), ConnectionClosed):
        raise t.exception()
    run_task.cancel()
  except ConnectionClosed:
    pass
  except Exception:
    logger.exception("phone link: session failed")       # details stay in server logs
  finally:
    read_task.cancel()
    link.fail_all()
    if call:
      await call.finish()
    try:
      await websocket.close(1000, "session ended")
    except Exception:  # noqa: BLE001
      pass
    logger.info("phone link: %s disconnected", device)
