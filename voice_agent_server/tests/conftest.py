"""Test setup: import the server packages from voice_agent_server/ with safe settings."""

import os
import sys
from pathlib import Path

import pytest

SERVER_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SERVER_DIR))

os.environ.update(
    OTEL_TO_CLOUD="false",
    GOOGLE_GENAI_USE_VERTEXAI="false",
    GOOGLE_API_KEY="test-key-not-used",
)


class FakeToolContext:
  """The part of ADK's ToolContext the tools use: a mutable session state."""

  def __init__(self, conversation_id: str = "test-conv"):
    self.state = {"conversation_id": conversation_id}


@pytest.fixture
def tool_context():
  return FakeToolContext()
