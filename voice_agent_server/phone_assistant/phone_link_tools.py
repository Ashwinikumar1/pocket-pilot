"""Phone tools that travel over the phone's own WebSocket.

The phone has no public address, so it dials OUT to /phone and the MCP JSON-RPC
messages flow back over that same socket (locally and on Cloud Run alike).

The phone is still the MCP *server* (it answers tools/list and tools/call); it's just
the network *client*. One PhoneLink per connection = one agent can only ever drive the
phone that opened the socket.
"""

import asyncio
import base64
import itertools
import logging

from google.adk.tools.base_tool import BaseTool
from google.adk.tools.base_toolset import BaseToolset
from google.genai import types

_log = logging.getLogger("voice_agent.phone_link")
CALL_TIMEOUT_S = 20
_MAX_TEXT = 20_000
_MAX_IMAGE_BYTES = 2 * 1024 * 1024


class PhoneLink:
  """Request/response MCP over an already-open WebSocket. `send` writes one JSON object."""

  def __init__(self, send):
    self._send = send
    self._ids = itertools.count(1)
    self._pending: dict[int, asyncio.Future] = {}
    self.tools: list[dict] = []

  async def request(self, method: str, params: dict | None = None) -> dict:
    rid = next(self._ids)
    fut = asyncio.get_running_loop().create_future()
    self._pending[rid] = fut
    try:
      await self._send({"type": "mcp", "msg": {"jsonrpc": "2.0", "id": rid, "method": method,
                                               "params": params or {}}})
      return await asyncio.wait_for(fut, CALL_TIMEOUT_S)
    finally:
      self._pending.pop(rid, None)

  def on_message(self, msg: dict) -> None:
    """Called by the channel for every {"type":"mcp"} frame from the phone."""
    rid = msg.get("id")
    fut = self._pending.get(rid) if isinstance(rid, int) else None
    if fut and not fut.done():
      fut.set_result(msg)

  def fail_all(self) -> None:
    for fut in self._pending.values():
      if not fut.done():
        fut.set_exception(ConnectionError("phone disconnected"))

  async def initialize(self, allowed: list[str]) -> None:
    await self.request("initialize", {"protocolVersion": "2025-06-18", "capabilities": {},
                                      "clientInfo": {"name": "phone-agent-cloud", "version": "0.1.0"}})
    listed = await self.request("tools/list")
    tools = (listed.get("result") or {}).get("tools") or []
    self.tools = [t for t in tools if t.get("name") in allowed]   # allowlist (least privilege)


class PhoneTool(BaseTool):
  def __init__(self, link: PhoneLink, spec: dict):
    super().__init__(name=spec["name"], description=spec.get("description", ""))
    self._link = link
    self._schema = spec.get("inputSchema") or {"type": "object", "properties": {}}

  def _get_declaration(self) -> types.FunctionDeclaration:
    return types.FunctionDeclaration(name=self.name, description=self.description,
                                     parameters_json_schema=self._schema)

  async def run_async(self, *, args, tool_context):
    try:
      reply = await self._link.request("tools/call", {"name": self.name, "arguments": args or {}})
    except (TimeoutError, ConnectionError) as e:
      return {"isError": True, "text": f"The phone did not respond ({type(e).__name__}). Tell the user."}
    if "error" in reply:
      return {"isError": True, "text": str(reply["error"].get("message", "error"))[:500]}
    result = reply.get("result") or {}
    content = result.get("content", [])
    texts = [c.get("text", "") for c in content if c.get("type") == "text"]
    for c in content:
      if c.get("type") == "image":
        texts.append(_share_image_with_model(c, tool_context))
    return {"isError": bool(result.get("isError")), "text": "\n".join(texts)[:_MAX_TEXT]}


def _share_image_with_model(item: dict, tool_context) -> str:
  """Function responses are text-only in Live mode, so a screenshot would reach the model as
  a useless base64 string. Instead we push it into the live session as an image frame (the
  same path as video frames), and tell the model to look at it."""
  try:
    data = base64.b64decode(item.get("data", ""), validate=True)
    if not data or len(data) > _MAX_IMAGE_BYTES or item.get("mimeType") not in ("image/jpeg", "image/png"):
      raise ValueError("bad image")
    queue = tool_context._invocation_context.live_request_queue  # pylint: disable=protected-access
    queue.send_realtime(types.Blob(data=data, mime_type=item["mimeType"]))
    return ("The screenshot was just shared with you as an image of the current screen. Look at it, "
            "then say briefly what you see and what you plan to do next.")
  except Exception:  # noqa: BLE001 - never fail the tool because of the image path
    _log.warning("Could not share screenshot with the model")
    return "(A screenshot was taken but could not be shown to you. Ask the user to describe the screen.)"


class PhoneLinkToolset(BaseToolset):
  def __init__(self, link: PhoneLink):
    super().__init__()
    self._link = link

  async def get_tools(self, readonly_context=None) -> list[BaseTool]:
    return [PhoneTool(self._link, spec) for spec in self._link.tools]
