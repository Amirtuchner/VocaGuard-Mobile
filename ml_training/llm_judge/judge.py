"""LLM scam judge (prototype, 2026-12-03).

Reads the rolling transcript of a phone call (noisy speech-to-text, both speakers
mixed, Hebrew/Russian/English/Arabic) and decides whether the CALLER is running a
scam. Meant to sit next to the keyword engine (server/scam_detector.py), called
every ~16 s on the last ~90 s of transcript.

Not wired into live calls. Sending call text to an external API needs a privacy
policy + Play Data safety update first.
"""
from __future__ import annotations

import time
from enum import Enum
from typing import List

import anthropic
from pydantic import BaseModel, Field

MODEL = "claude-opus-5-5"


class ScamType(str, Enum):
    # Same names as the app's io.vocaguard.data.ScamType, so the server can
    # pass the verdict straight through in the FCM alert.
    IRS_SCAM = "IRS_SCAM"
    TECH_SUPPORT = "TECH_SUPPORT"
    BANK_FRAUD = "BANK_FRAUD"
    LOTTERY_PRIZE = "LOTTERY_PRIZE"
    SOCIAL_SECURITY = "SOCIAL_SECURITY"
    ROBOCALL = "ROBOCALL"
    PHISHING = "PHISHING"
    INSURANCE = "INSURANCE"
    INVESTMENT_SCAM = "INVESTMENT_SCAM"
    DONATION_FRAUD = "DONATION_FRAUD"
    ROMANCE_SCAM = "ROMANCE_SCAM"
    DELIVERY_SCAM = "DELIVERY_SCAM"
    JOB_SCAM = "JOB_SCAM"
    SOCIAL_ENGINEERING = "SOCIAL_ENGINEERING"
    FAMILY_EMERGENCY = "FAMILY_EMERGENCY"
    NONE = "NONE"


class Verdict(BaseModel):
    is_scam: bool = Field(description="True only if the caller is pursuing money, codes, card/bank details, ID documents, account access or remote access under a false pretext.")
    confidence: float = Field(description="0.0-1.0 confidence that this call is a scam.")
    scam_type: ScamType
    evidence: List[str] = Field(description="Up to 3 short verbatim quotes from the transcript that support the verdict. Empty if not a scam.")
    explanation: str = Field(description="One short English sentence.")


SYSTEM = """You protect elderly people in Israel from phone scams. You read the live transcript of an incoming phone call and decide whether the caller is a scammer.

About the transcript:
- It is automatic speech-to-text of a phone call: noisy, partly wrong, no punctuation guarantees, and both speakers are mixed together without labels. Infer who says what from context.
- It may be in Hebrew, Russian, English or Arabic, or a mix. Names of Israeli institutions are often garbled (e.g. "Битвы Охлеумии" = Bituach Leumi / ביטוח לאומי).
- It is only the last minute or two of the call so far; the call may still be in progress. Judge on what is there.

A call is a scam when the caller uses a false identity or a false story to get the person to hand over something of value: money or transfers (bank transfer, Bit, PayBox, gift cards, crypto), card numbers / expiry / CVV, one-time codes or passwords, ID or passport copies, account access, or installing remote-access apps. Common Israeli patterns: fake bank/police/Bituach Leumi/tax authority/Israel Post, a "relative in trouble" needing money, fake investment managers and trading platforms, refund/recovery services, fake EU-citizenship or benefit offers, prize or delivery fees, "your account is blocked" codes.

Strong signals: an unexpected offer or threat that leads to a request for money, codes, card or ID details; pressure, urgency or secrecy ("don't tell the bank", "don't hang up"); claims of prior contact or an existing "client card" the person doesn't recognise; impersonating relatives or officials.

Legitimate calls also mention money, banks, cards and family. These are NOT scams on their own: a business taking card details for an order the person placed; a bank confirming a transaction without asking for codes or passwords; a lawyer or service the person contacted asking for documents; a real family member asking for money; a doctor, courier, school or agency arranging something; surveys and sales calls that don't ask for sensitive data. A false alarm frightens a vulnerable person and erodes trust in the app, so flag only when the caller's goal of extracting something of value under a pretext is clear from the transcript. If it is ambiguous so far, answer is_scam=false with a moderate confidence; you will see more of the call later.

Quote evidence verbatim from the transcript (in its original language)."""


def make_client() -> anthropic.Anthropic:
    return anthropic.Anthropic()


HAIKU = "claude-haiku-5-5"

# $ per million tokens: input, output, cache read, cache write (5-min)
PRICES = {
    "claude-opus-5-5": (4.0, 20.0, 0.20, 5.0),
    "claude-haiku-5-5": (0.10, 0.50, 0.01, 0.125),
}


def judge(client: anthropic.Anthropic, transcript_window: str,
          model: str = MODEL) -> tuple[Verdict | None, float, dict]:
    """Returns (verdict or None on refusal, seconds, usage dict)."""
    t0 = time.monotonic()
    # Server-side refusal fallback where the model supports it (not Haiku 5.5).
    extra = ({"betas": ["server-side-fallback-2026-07-01"], "fallbacks": "default"}
             if model != HAIKU else {})
    response = client.beta.messages.parse(
        model=model,
        max_tokens=4000,
        **extra,
        cache_control={"type": "ephemeral"},
        output_config={"effort": "low"},
        system=SYSTEM,
        messages=[{
            "role": "user",
            "content": f"<call_transcript>\n{transcript_window}\n</call_transcript>\n\nIs the caller running a scam?",
        }],
        output_format=Verdict,
    )
    elapsed = time.monotonic() - t0
    u = response.usage
    usage = {"in": u.input_tokens, "out": u.output_tokens,
             "cache_read": u.cache_read_input_tokens or 0,
             "cache_write": u.cache_creation_input_tokens or 0}
    if response.stop_reason == "refusal":
        return None, elapsed, usage
    return response.parsed_output, elapsed, usage
