"""Re-export of server/llm_judge.py so the evaluation scripts always test the
exact prompt and policy that runs on live calls."""
import os, sys

sys.path.insert(0, os.path.abspath(os.path.join(os.path.dirname(__file__), "..", "..", "server")))
from llm_judge import (  # noqa: E402,F401
    judge, make_client, cascade, MODEL, HAIKU, PRICES, Verdict, ScamType, SYSTEM,
    HAIKU_ALONE, ESCALATE, OPUS_CONFIRM,
)
