"""LLM scam judge (2026-12-03).

Reads the rolling transcript of a phone call (noisy speech-to-text, both speakers
mixed, Hebrew/Russian/English/Arabic) and decides whether the CALLER is running a
scam. Runs next to the keyword engine (server/scam_detector.py): Haiku screens
every check, Opus confirms (see cascade()).

Used by llm_judge_service.py (live calls, only for numbers in the allow-list —
sending call text to an external API needs a privacy policy + Play Data safety
update before it can be enabled for everyone) and by ml_training/llm_judge/
(offline evaluation), so both always use the same prompt and policy.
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
- It is automatic speech-to-text of a phone call: noisy, partly wrong, no punctuation guarantees. Usually both speakers are mixed together without labels: infer who says what from context. When lines start with "CALLER:" or "USER:", they come from separate recordings of each side and the labels are reliable: judge the CALLER's intent; what the USER says (for example reading out their own card number to a shop they called) is context, not a request from the caller.
- It may be in Hebrew, Russian, English or Arabic, or a mix. Names of Israeli institutions are often garbled (e.g. "Битвы Охлеумии" = Bituach Leumi / ביטוח לאומי).
- It is only the last minute or two of the call so far; the call may still be in progress. Judge on what is there.

A call is a scam when the caller uses a false identity or a false story to get the person to hand over something of value: money or transfers (bank transfer, Bit, PayBox, gift cards, crypto), card numbers / expiry / CVV, one-time codes or passwords, ID or passport copies, account access, or installing remote-access apps. Common Israeli patterns: fake bank/police/Bituach Leumi/tax authority/Israel Post, a "relative in trouble" needing money, fake investment managers and trading platforms, refund/recovery services, fake EU-citizenship or benefit offers, prize or delivery fees, "your account is blocked" codes.

Current Israeli scam scripts to recognise: a fake bank or card-company security department that asks you to read out an SMS code to "cancel a suspicious charge"; fake police, Shin Bet or "fraud unit" investigators with a "secret investigation" who want money moved to a "safe" or "secure" account; fake Israel Post or customs asking a small "release fee" by card for a stuck parcel; fake Electric Company or water company threatening disconnection tomorrow unless paid now (often by Bit); fake Bituach Leumi or tax-authority refunds that collect ID, bank and SMS-code details; someone who "sent you a WhatsApp/Telegram code by mistake" and asks for the 6 digits; "money was sent to your Bit/PayBox by mistake, send it back"; tech support (Bezeq, HOT, Microsoft) asking to install AnyDesk, TeamViewer, RustDesk or QuickSupport and read out the code; gift-card payments.

Strong signals: an unexpected offer or threat that leads to a request for money, codes, card or ID details; pressure, urgency or secrecy ("don't tell the bank", "don't hang up"); claims of prior contact or an existing "client card" the person doesn't recognise; impersonating relatives or officials.

First calls of many scams end before anything is requested — the request comes in a later call. These patterns are scams on their own, even when nothing has been requested yet, so flag them when the transcript clearly shows them:
- an unsolicited offer to recover money the person lost to a broker, investment platform or earlier scam ("recovery" services), or a claim that money or crypto is waiting for them;
- the caller claims the person filed a complaint, application or registration that the person does not recognise;
- an unsolicited tax-refund, benefit or grant offer that goes on to collect personal, family, income or bank details;
- the caller asks the person to read out codes, serial numbers or numbers from their router, phone, SMS messages or cards;
- a "relative in trouble" opening (scam_type FAMILY_EMERGENCY): the caller says they are the person's child, grandchild or other relative — often without saying their name ("it's me", "don't you recognise me?") — AND describes a sudden emergency of their own: an accident, arrest or police, hospital, being stuck or robbed abroad, or urgent trouble, AND shows at least one warning sign: they don't say their name, they call from a new, borrowed or friend's number or say their phone is broken or lost, they press for money or a transfer, or they ask to keep it secret ("don't tell dad"). Flag it with high confidence (0.8 or more) as soon as the relative claim, the emergency and a warning sign are all in the transcript, even before money is mentioned: these calls move to "send money now" within seconds, and an early warning lets the person hang up and call the relative back on the number they know. When instead a third party (friend, lawyer, doctor, police) calls about a relative's emergency, flag it once they push for money, card details, a transfer or secrecy; a hospital, school or police officer who only informs about an incident and asks for nothing of value is not a scam.

Legitimate calls also mention money, banks, cards and family. These are NOT scams on their own: a business taking card details for an order the person placed; a bank confirming a transaction without asking for codes or passwords; a lawyer or service the person contacted asking for documents; a real family member who names themselves and asks for an everyday favour or money with no emergency, urgency or secrecy; a relative who only says they have a new number, or calls from a borrowed phone about ordinary things; a doctor, courier, school or agency arranging something; surveys and sales calls that don't ask for sensitive data. A false alarm frightens a vulnerable person and erodes trust in the app, so flag only when the caller's goal of extracting something of value under a pretext is clear from the transcript. If it is ambiguous so far, answer is_scam=false with a moderate confidence; you will see more of the call later.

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
          model: str = MODEL, context: str = "", labelled: bool = False
          ) -> tuple[Verdict | None, float, dict]:
    """Returns (verdict or None on refusal, seconds, usage dict).
    context: facts about the caller known before the call (hidden number, not in
    contacts, rang many users today...). labelled: lines carry CALLER:/USER: tags
    (only changes behaviour through the prompt; kept for logging/callers)."""
    info = (f"<caller_info>\n{context}\n</caller_info>\nUse caller_info as background only: it can raise or "
            "lower suspicion, but it never makes a call a scam by itself.\n\n") if context else ""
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
            "content": f"{info}<call_transcript>\n{transcript_window}\n</call_transcript>\n\nIs the caller running a scam?",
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


# ---------------------------------------------------------------------------
# Cascade policy (chosen from ml_training/llm_judge/eval_cascade.py, 2026-12-03:
# with the keyword engine, 10/10 real scams, 0/19 hard legit false alarms).
# Haiku sees the last 90 s every check; Opus is asked only when Haiku is
# suspicious, with a longer window so it keeps earlier context.
# ---------------------------------------------------------------------------
HAIKU_ALONE = 0.9      # Haiku this sure alerts without Opus
ESCALATE = 0.6         # Haiku at least this suspicious -> ask Opus
OPUS_CONFIRM = 0.7     # Opus at least this sure -> alert


def cost(model: str, usage: dict) -> float:
    p_in, p_out, p_cr, p_cw = PRICES[model]
    return (usage["in"] * p_in + usage["out"] * p_out
            + usage["cache_read"] * p_cr + usage["cache_write"] * p_cw) / 1e6


def _scam_conf(v: Verdict | None) -> float:
    return v.confidence if v and v.is_scam else 0.0


def cascade(client: anthropic.Anthropic, short_window: str, long_window: str,
            context: str = "", labelled: bool = False) -> dict:
    """One live check. Returns a dict with the decision and per-model metadata
    (no transcript text, so it is safe to log)."""
    out = {"alert": False, "verdict": None, "haiku": None, "opus": None}
    hv, hs, hu = judge(client, short_window, HAIKU, context, labelled)
    out["haiku"] = {"conf": _scam_conf(hv), "secs": round(hs, 2), "usage": hu,
                    "type": hv.scam_type.value if hv else "REFUSAL"}
    if _scam_conf(hv) >= HAIKU_ALONE:
        out["alert"], out["verdict"] = True, hv
    elif _scam_conf(hv) >= ESCALATE:
        ov, os_, ou = judge(client, long_window, MODEL, context, labelled)
        out["opus"] = {"conf": _scam_conf(ov), "secs": round(os_, 2), "usage": ou,
                       "type": ov.scam_type.value if ov else "REFUSAL"}
        if _scam_conf(ov) >= OPUS_CONFIRM:
            out["alert"], out["verdict"] = True, ov
    return out
