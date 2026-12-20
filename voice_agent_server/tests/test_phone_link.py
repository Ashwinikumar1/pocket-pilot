"""/phone channel end to end with a fake phone and a fake Live call (no Gemini needed)."""

import asyncio
import json
import os

import pytest
from websockets.asyncio.client import connect
from websockets.asyncio.server import serve
from websockets.exceptions import InvalidStatus

PHONE_TOKEN = "p" * 48
os.environ["PHONE_LINK_TOKEN"] = PHONE_TOKEN

import server  # noqa: E402  (reads PHONE_LINK_TOKEN at import via channels.phone_link)
from channels import phone_link  # noqa: E402
from phone_assistant.phone_link_tools import PhoneLink, PhoneLinkToolset  # noqa: E402

phone_link._TOKEN = PHONE_TOKEN

PHONE_TOOLS = [{"name": n, "description": n, "inputSchema": {"type": "object", "properties": {}}}
               for n in ("get_screen", "open_app", "send_sms")]   # send_sms is NOT allowlisted


class FakeCall:
  def __init__(self, link):
    self.link, self.audio, self.texts, self.tool_result = link, bytearray(), [], None
    self.done = asyncio.Event()

  def send_audio(self, pcm, rate=16000):
    self.audio.extend(pcm)

  def send_text(self, text):
    self.texts.append(text)

  async def run(self, emit):
    tools = await PhoneLinkToolset(self.link).get_tools()
    self.tool_names = [t.name for t in tools]
    get_screen = next(t for t in tools if t.name == "get_screen")
    self.tool_result = await get_screen.run_async(args={}, tool_context=None)
    await emit("audio", data=b"\x01\x00" * 240)
    await emit("transcript", role="agent", text="hi", partial=False)
    await self.done.wait()

  async def finish(self):
    pass


async def _scenario():
  calls = []

  async def start_call(info, link):
    call = FakeCall(link)
    calls.append(call)
    return call

  async def handler(ws):
    await phone_link.handle(ws, start_call=start_call, make_link=PhoneLink,
                            allowed_tools=["get_screen", "open_app"])

  async with serve(handler, "127.0.0.1", 0, process_request=server.process_request) as srv:
    port = srv.sockets[0].getsockname()[1]
    url = f"ws://127.0.0.1:{port}/phone"

    with pytest.raises(InvalidStatus):                      # wrong token -> 401
      async with connect(url, additional_headers={"Authorization": "Bearer nope"}):
        pass

    async with connect(url, additional_headers={"Authorization": f"Bearer {PHONE_TOKEN}"}) as ws:
      await ws.send(json.dumps({"type": "hello", "device": "android", "timezone": "Europe/Berlin"}))
      got_audio, got_ready, got_transcript = False, False, False
      async for raw in ws:
        if isinstance(raw, bytes):
          got_audio = True
        else:
          msg = json.loads(raw)
          if msg["type"] == "mcp":                          # act as the phone's MCP server
            req = msg["msg"]
            result = {"initialize": {"protocolVersion": "2025-06-18"},
                      "tools/list": {"tools": PHONE_TOOLS},
                      "tools/call": {"content": [{"type": "text", "text": "App: settings"}],
                                     "isError": False}}[req["method"]]
            await ws.send(json.dumps({"type": "mcp", "msg": {"jsonrpc": "2.0", "id": req["id"],
                                                             "result": result}}))
          elif msg["type"] == "ready":
            got_ready = True
            await ws.send(b"\x00\x00" * 160)                 # mic audio
          elif msg["type"] == "transcript":
            got_transcript = True
        if got_audio and got_ready and got_transcript:
          break
      await asyncio.sleep(0.1)
      call = calls[0]
      assert call.tool_names == ["get_screen", "open_app"]   # send_sms filtered out
      assert call.tool_result == {"isError": False, "text": "App: settings"}
      assert call.texts and len(call.audio) == 320
      call.done.set()


def test_phone_link_end_to_end():
  asyncio.run(asyncio.wait_for(_scenario(), 15))


def test_unconfigured_token_rejects(monkeypatch):
  monkeypatch.setattr(phone_link, "_TOKEN", "")
  assert not phone_link.authorized({"Authorization": "Bearer " + "x" * 40})
