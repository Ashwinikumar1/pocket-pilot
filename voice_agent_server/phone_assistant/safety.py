"""Minimal guardrails enforced in code, not just in the prompt.

ADK runs `before_tool` before every tool call. Returning a dict skips the tool and
gives that dict to the model as the result, so a prompt injection on screen cannot
talk its way past these checks.

Phase 3 of the roadmap replaces this with a full policy engine (enforced on the phone,
with user confirmation the model cannot fake). TODO(security): that phase.
"""

import logging
import os
import re

_log = logging.getLogger("voice_agent.safety")

READ_ONLY_TOOLS = {"get_screen", "list_apps", "take_screenshot", "wait"}
MAX_ACTIONS_PER_CALL = int(os.getenv("PHONE_MAX_ACTIONS_PER_CALL", "80"))

# Apps the agent must never open: money, credentials, device admin.
_BLOCKED_APP_WORDS = re.compile(
    r"pay|bank|wallet|upi|paytm|phonepe|bhim|card|finance|loan|invest|trading|"
    r"password|authenticator|vault|1password|lastpass|bitwarden|dashlane|keeper",
    re.IGNORECASE,
)
_EXTRA_BLOCKED = {p.strip().lower() for p in os.getenv("PHONE_BLOCKED_APPS", "").split(",") if p.strip()}


def _blocked(reason: str) -> dict:
  return {"status": "blocked", "reason": reason,
          "next_step": "Do not retry. Tell the user briefly that this is not allowed."}


def before_tool(tool, args, tool_context):
  name = getattr(tool, "name", "")

  if name == "open_app":
    target = str(args.get("name", ""))
    if _BLOCKED_APP_WORDS.search(target) or target.lower() in _EXTRA_BLOCKED:
      _log.warning("Blocked open_app for a protected app category")
      return _blocked("Payment, banking and password apps are off limits.")

  if name not in READ_ONLY_TOOLS:
    count = int(tool_context.state.get("phone_actions", 0)) + 1
    tool_context.state["phone_actions"] = count
    if count > MAX_ACTIONS_PER_CALL:
      return _blocked(f"Action limit of {MAX_ACTIONS_PER_CALL} for this call reached.")

  return None  # allow
