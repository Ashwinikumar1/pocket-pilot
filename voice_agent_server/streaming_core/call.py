"""One voice session, independent of the channel that carries its audio.

A channel (channels/phone_link.py) only:
  1. builds a CallInfo from its handshake (device id, session id, timezone);
  2. feeds PCM16 16 kHz mic audio to call.send_audio() and plays the PCM16 24 kHz
     audio it receives;
  3. renders emit(type, **data) events in its own wire protocol.

Everything else (ADK session, agent, transcript) lives here.

    channel ──CallInfo──▶ Call.start() ──▶ ADK session (user_id=device, session_id=session id)
    channel ──send_audio/send_text──▶ Call ──▶ LiveVoiceSession ──▶ Gemini Live
    channel ◀──emit(type, **data)── Call ◀── LiveVoiceSession ◀── ADK events
"""

import re
from dataclasses import dataclass
from typing import Awaitable, Callable

from google.adk.runners import Runner

from .gcs_logger import TranscriptLogger
from .live_session import LiveVoiceSession
from .utils import SEND_SAMPLE_RATE, get_datetime_info

# Transcripts made only of markers like "<no speech>", "<noise>" or "{pause}".
_MARKERS_ONLY = re.compile(r"\s*(?:(?:<[^<>]{1,40}>|\{[^{}]{1,40}\})\s*)+")

Emit = Callable[..., Awaitable[None]]


@dataclass(frozen=True)
class CallInfo:
  """Who is connected and on which channel, known when the session starts."""
  user_id: str                # device id: ADK user_id
  conversation_id: str        # unique per session: ADK session_id + transcript id
  channel: str                # e.g. "phone"
  timezone: str | None = None


class Call:
  """A running voice session. Create with `await Call.start(...)`."""

  def __init__(self, info: CallInfo, ctx: dict, live: LiveVoiceSession, transcript: TranscriptLogger):
    self.info = info
    self.ctx = ctx                      # {"timezone","date","time","greeting"}
    self.live = live
    self.transcript = transcript

  @classmethod
  async def start(cls, info: CallInfo, *, session_service, app_name: str,
                  agent_factory: Callable[[dict], object], run_config) -> "Call":
    ctx = get_datetime_info(info.timezone)
    state = {**ctx, "conversation_id": info.conversation_id, "channel": info.channel}
    await session_service.create_session(app_name=app_name, user_id=info.user_id,
                                         session_id=info.conversation_id, state=state)
    runner = Runner(app_name=app_name, agent=agent_factory(ctx), session_service=session_service)
    transcript = TranscriptLogger(info.conversation_id, channel=info.channel, timezone=ctx["timezone"])
    live = LiveVoiceSession(runner=runner, user_id=info.user_id, session_id=info.conversation_id,
                            run_config=run_config, transcript=transcript)
    return cls(info, ctx, live, transcript)

  # --- Channel -> model --------------------------------------------------------
  def send_audio(self, pcm16: bytes, rate: int = SEND_SAMPLE_RATE):
    self.live.send_audio(pcm16, rate)

  def send_text(self, text: str):
    self.live.send_text(text)

  # --- Model -> channel --------------------------------------------------------
  async def run(self, emit: Emit):
    """Streams model events to the channel until the live session ends."""

    async def forward(kind, **data):
      if kind == "transcript" and _MARKERS_ONLY.fullmatch(data.get("text") or ""):
        return  # "<no speech>", "{pause}": transcription markers, not words
      await emit(kind, **data)

    await self.live.run(forward)

  async def finish(self):
    """Closes the live connection and saves the transcript (once)."""
    self.live.close()
    await self.transcript.save()
