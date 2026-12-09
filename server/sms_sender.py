"""The one place VocaGuard sends SMS (Twilio).

Sender by destination (2026-12-09, user request: a +1 number texting Israelis
looks suspicious):
  - Israel (+972): the alphanumeric sender "VocaGuard". Israeli phones show the
    name instead of a number. Twilio allows it for Israel without registration
    below 30k SMS/month for Israel-based companies. Replies are impossible
    (we never need them). An 03 number isn't an option: Israeli landlines can't
    send SMS, and Twilio's Israeli numbers aren't SMS-capable.
  - Everyone else: the Twilio number in twilio_number.txt (a US number). US
    delivery additionally needs the US enabled in Twilio's SMS geo permissions
    and the number registered (A2P 10DLC / toll-free verification).

If Twilio refuses the name at send time, the same message is retried once from
the number, so nothing is lost.
"""
import os

from twilio.base.exceptions import TwilioRestException
from twilio.rest import Client

_SECRETS = "/opt/vocaguard"
SENDER_NAME_FILE = f"{_SECRETS}/twilio_sender_il.txt"   # optional override of "VocaGuard"
DEFAULT_NAME = "VocaGuard"

# Twilio errors that mean "this From can't be used for this To" (sync, at create).
_NAME_REFUSED = {21212, 21606, 21612, 21614, 21660}

_client = None


def _read(name: str) -> str:
    with open(f"{_SECRETS}/{name}") as f:
        return f.read().strip()


def client() -> Client:
    global _client
    if _client is None:
        _client = Client(_read("twilio_sid.txt"), _read("twilio_token.txt"))
    return _client


def number() -> str:
    return _read("twilio_number.txt")


def sender_for(to: str) -> str:
    """'VocaGuard' for Israeli numbers, else the Twilio number."""
    if to.lstrip("+").startswith("972"):
        name = DEFAULT_NAME
        if os.path.exists(SENDER_NAME_FILE):
            name = _read("twilio_sender_il.txt") or DEFAULT_NAME
        return name
    return number()


def send(to: str, body: str):
    """Send one SMS; `to` in E.164 (+972…, +1…) or digits. Returns the Twilio
    message. Raises like messages.create if both senders fail."""
    to = to if to.startswith("+") else "+" + to
    sender = sender_for(to)
    try:
        return client().messages.create(to=to, from_=sender, body=body)
    except TwilioRestException as e:
        if sender.startswith("+") or e.code not in _NAME_REFUSED:
            raise
        return client().messages.create(to=to, from_=number(), body=body)
