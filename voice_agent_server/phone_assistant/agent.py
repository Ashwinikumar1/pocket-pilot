"""Pocket Pilot agent: a Gemini Live voice agent that operates an Android phone via MCP.

The phone's tools come from the Android app's MCP server (see ../app), over the
phone's own WebSocket (channels/phone_link.py). server.py only needs
`create_root_agent(ctx, phone_link)` and `warm_up_model()`.
"""

import logging
import os
import threading
from datetime import datetime

import google.auth
from google.adk.agents import Agent
from google.adk.models import Gemini
from google.auth.transport.requests import Request

from .phone_link_tools import PhoneLinkToolset
from .prompt import phone_instruction
from .safety import before_tool

LIVE_MODEL = os.getenv("VOICE_AGENT_MODEL", "gemini-3.8-live")
ROOT_AGENT_NAME = "phone_agent"
_CREDS_REFRESH_S = 45 * 60
_log = logging.getLogger("voice_agent")

# Only these phone tools are exposed to the model (least privilege). Anything new the
# phone adds later stays hidden until it is reviewed and listed here.
ALLOWED_TOOLS = [
    "get_screen", "tap_element", "tap", "swipe", "scroll", "type_text",
    "press_key", "open_app", "list_apps", "open_url", "take_screenshot", "wait",
]


# --- One model object shared by every session ----------------------------------------
_creds = None
if os.getenv("GOOGLE_GENAI_USE_VERTEXAI", "").lower() in ("1", "true"):
  try:
    _creds, _ = google.auth.default(scopes=["https://www.googleapis.com/auth/cloud-platform"])
  except google.auth.exceptions.DefaultCredentialsError:
    _log.warning("No Google credentials found: each session will look them up itself")
_MODEL = Gemini(model=LIVE_MODEL, client_kwargs={"credentials": _creds} if _creds else None)


def warm_up_model() -> None:
  """Loads shared credentials now and keeps them fresh (call once at startup)."""
  if _creds is None:
    return

  def refresh_forever():
    while True:
      try:
        _creds.refresh(Request())
        _log.info("Vertex AI credentials refreshed")
      except Exception:  # noqa: BLE001 - retried; sessions refresh on demand
        _log.exception("Vertex AI credentials refresh failed")
      threading.Event().wait(_CREDS_REFRESH_S)

  threading.Thread(target=refresh_forever, name="vertex-creds", daemon=True).start()


def create_root_agent(ctx: dict | None, phone_link) -> Agent:
  """The agent for one session; its tools go over that phone's own socket."""
  ctx = ctx or {}
  today = ctx.get("date") or datetime.now().strftime("%Y-%m-%d")
  tools = [PhoneLinkToolset(phone_link)]
  return Agent(
      name=ROOT_AGENT_NAME,
      model=_MODEL,
      description="Voice assistant that operates the user's Android phone.",
      instruction=phone_instruction(today),
      tools=tools,
      before_tool_callback=before_tool,
  )
