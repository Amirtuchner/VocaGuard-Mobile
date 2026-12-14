#!/usr/bin/env python3
"""Organization alert delivery (step 3, 2026-12-14): SMS, email and webhook.

Runs as its own service (vocaguard-notifier.service) so a slow SMS provider or a
customer's broken webhook can never delay the alert on the member's phone: the
detector only writes the alert row; this loop picks it up within POLL_S seconds.

  1. queue: new organization alerts (alerts.notified_at IS NULL) are matched
     against each enabled recipient's filters (org_notify) and one
     notify_deliveries row is created per match.
  2. send: due deliveries are sent; failures retry with backoff, MAX_ATTEMPTS.

Email needs /opt/vocaguard/smtp.json ({"host", "port", "username", "password",
"from", "from_name"}, port 587 STARTTLS); without it email recipients fail with
"email not configured" and the dashboard doesn't offer email.
"""
import hashlib
import hmac
import http.client
import ipaddress
import json
import logging
import os
import signal
import smtplib
import socket
import ssl
import sys
import time
import urllib.parse
from datetime import datetime
from email.message import EmailMessage
from zoneinfo import ZoneInfo

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import org_store  # noqa: E402

DB_PATH = os.environ.get("VG_DB", org_store.DB_PATH)
SMTP_CONFIG = os.environ.get("VG_SMTP_CONFIG", "/opt/vocaguard/smtp.json")
DASH_URL = "https://dashboard.vocaguard.com"
POLL_S = 3
LOOKBACK_S = 3600          # alerts older than this when first seen (downtime) are not sent
MAX_ATTEMPTS = 5
BACKOFF_S = (30, 120, 600, 1800)
SMS_PER_ORG_HOUR = 30
WEBHOOK_TIMEOUT_S = 5
TZ = ZoneInfo("Asia/Jerusalem")

log = logging.getLogger("vocaguard.notifier")

TYPE_NAMES = {
    "BANK_FRAUD": ("Bank fraud", "הונאת בנק"),
    "SOCIAL_ENGINEERING": ("Impersonation / manipulation", "התחזות ומניפולציה"),
    "FAMILY_EMERGENCY": ("Relative in trouble", "קרוב משפחה בצרה"),
    "INVESTMENT_SCAM": ("Investment scam", "הונאת השקעות"),
    "PHISHING": ("Phishing for details", "פישינג – גניבת פרטים"),
    "TECH_SUPPORT": ("Fake tech support", "תמיכה טכנית מזויפת"),
    "IRS_SCAM": ("Fake tax authority", "התחזות לרשות המסים"),
    "SOCIAL_SECURITY": ("Fake National Insurance", "התחזות לביטוח לאומי"),
    "ARREST_SCAM": ("Fake police / arrest", "התחזות למשטרה"),
    "DELIVERY_SCAM": ("Fake delivery", "משלוח מזויף"),
    "LOTTERY_PRIZE": ("Prize / lottery", "זכייה בפרס"),
    "JOB_SCAM": ("Job scam", "הונאת עבודה"),
    "ROMANCE_SCAM": ("Romance scam", "הונאה רומנטית"),
    "INSURANCE": ("Insurance scam", "הונאת ביטוח"),
    "DONATION_FRAUD": ("Fake donation", "תרומה מזויפת"),
    "ROBOCALL": ("Robocall", "שיחה אוטומטית"),
    "UNKNOWN": ("Other scam", "הונאה אחרת"),
}
SOURCE_NAMES = {"ai": ("AI check", "בדיקת AI"), "keywords": ("Keyword engine", "מנוע מילות מפתח"),
                "user": ("Member report", "דיווח עובד/ת")}


def type_name(t, lang):
    names = TYPE_NAMES.get(t or "UNKNOWN")
    if names:
        return names[1] if lang == "he" else names[0]
    return (t or "").replace("_", " ").capitalize()


def source_kind(source):
    s = source or ""
    return "ai" if s.startswith("llm") else "user" if s.startswith("user") else "keywords"


# ---------------------------------------------------------------------------
# Queueing
# ---------------------------------------------------------------------------

def recipient_matches(r, a) -> bool:
    """r: org_notify row dict, a: alert row dict."""
    if a["status"] == "missed":
        return bool(r["include_missed"])
    if r["types"]:
        if (a["scam_type"] or "UNKNOWN") not in set(r["types"].split(",")):
            return False
    conf = a["confidence"]
    return conf is None or conf >= (r["min_confidence"] or 0)


def queue_new_alerts(conn, now) -> int:
    prev, conn.row_factory = conn.row_factory, _dict_row
    try:
        # Consumer alerts, alerts seen too late (downtime) and alerts already closed: skip.
        conn.execute("UPDATE alerts SET notified_at=? WHERE notified_at IS NULL AND "
                     "(org_id IS NULL OR created_at <= ? OR status NOT IN ('open', 'missed'))",
                     (now, now - LOOKBACK_S))
        alerts = conn.execute("SELECT id, org_id, scam_type, confidence, status FROM alerts "
                              "WHERE notified_at IS NULL").fetchall()
        queued = 0
        for a in alerts:
            for r in conn.execute("SELECT id, types, min_confidence, include_missed FROM org_notify "
                                  "WHERE org_id=? AND enabled=1", (a["org_id"],)).fetchall():
                if recipient_matches(r, a):
                    cur = conn.execute("INSERT OR IGNORE INTO notify_deliveries (alert_id, notify_id, org_id, "
                                       "next_at, created_at) VALUES (?, ?, ?, ?, ?)",
                                       (a["id"], r["id"], a["org_id"], now, now))
                    queued += cur.rowcount
            conn.execute("UPDATE alerts SET notified_at=? WHERE id=?", (now, a["id"]))
        conn.commit()
        return queued
    finally:
        conn.row_factory = prev


def _dict_row(cursor, row):
    return {d[0]: v for d, v in zip(cursor.description, row)}


# ---------------------------------------------------------------------------
# Messages
# ---------------------------------------------------------------------------

def build_context(conn, d) -> dict:
    """Everything a message needs for delivery row d (dict)."""
    prev, conn.row_factory = conn.row_factory, _dict_row
    try:
        org = conn.execute("SELECT id, name, language, share_reason FROM organizations WHERE id=?",
                           (d["org_id"],)).fetchone()
        ctx = {"org": org, "lang": (org or {}).get("language") or "he", "alert": None, "member": None}
        if d["alert_id"] is not None:
            a = conn.execute("SELECT * FROM alerts WHERE id=?", (d["alert_id"],)).fetchone()
            if a:
                m = conn.execute("SELECT rowid AS id, label FROM org_members WHERE phone_number=?",
                                 (a["phone_number"],)).fetchone()
                ctx["alert"] = a
                ctx["member"] = {"id": m["id"] if m else None,
                                 "name": (m and m["label"]) or org_store.mask_phone(a["phone_number"])}
        return ctx
    finally:
        conn.row_factory = prev


def _when(epoch, lang):
    t = datetime.fromtimestamp(epoch, TZ)
    return t.strftime("%d/%m %H:%M")


def sms_text(ctx) -> str:
    he = ctx["lang"] == "he"
    a, org = ctx["alert"], ctx["org"]
    if a is None:
        return (f"VocaGuard: הודעת בדיקה. התראות הונאה של {org['name']} יישלחו למספר הזה." if he else
                f"VocaGuard: test message. Scam alerts for {org['name']} will be sent to this number.")
    who, when, caller = ctx["member"]["name"], _when(a["created_at"], ctx["lang"]), a["caller_masked"]
    if a["status"] == "missed":
        return (f"VocaGuard: {who} דיווח/ה ששיחה מ-{caller} ב-{when} הייתה הונאה. פרטים: {DASH_URL}" if he else
                f"VocaGuard: {who} reported that a call from {caller} at {when} was a scam. Details: {DASH_URL}")
    tn = type_name(a["scam_type"], ctx["lang"])
    return (f"VocaGuard: שיחה חשודה כהונאה ({tn}) אצל {who}, {when}. מתקשר: {caller}. פרטים: {DASH_URL}" if he else
            f"VocaGuard: suspected scam call ({tn}) to {who} at {when}. Caller: {caller}. Details: {DASH_URL}")


def email_text(ctx) -> tuple[str, str]:
    """(subject, body)."""
    he = ctx["lang"] == "he"
    a, org = ctx["alert"], ctx["org"]
    if a is None:
        return (("VocaGuard: הודעת בדיקה" if he else "VocaGuard: test message"),
                (f"זוהי הודעת בדיקה. התראות הונאה של {org['name']} יישלחו לכתובת הזו.\n\n{DASH_URL}" if he else
                 f"This is a test. Scam alerts for {org['name']} will be sent to this address.\n\n{DASH_URL}"))
    who, when = ctx["member"]["name"], _when(a["created_at"], ctx["lang"])
    lines = []
    if a["status"] == "missed":
        subject = f"VocaGuard: דיווח על שיחת הונאה – {who}" if he else f"VocaGuard: scam call reported by {who}"
        lines.append(f"{who} דיווח/ה ששיחה הייתה הונאה, אף שלא זוהתה." if he else
                     f"{who} reported a call as a scam that VocaGuard did not flag.")
    else:
        subject = (f"VocaGuard: שיחה חשודה כהונאה – {who}" if he else f"VocaGuard: suspected scam call – {who}")
        lines.append("VocaGuard זיהה שיחה חשודה כהונאה." if he else "VocaGuard flagged a suspected scam call.")
    lines.append("")
    rows = [(("עובד/ת", "Member"), who), (("זמן", "Time"), when), (("מתקשר", "Caller"), a["caller_masked"]),
            (("סוג", "Type"), type_name(a["scam_type"], ctx["lang"])),
            (("זוהה על ידי", "Detected by"), SOURCE_NAMES[source_kind(a["source"])][1 if he else 0])]
    if a["confidence"] is not None and a["status"] != "missed":
        rows.append(((("ודאות", "Confidence")), f"{round(a['confidence'] * 100)}%"))
    if a["reason"] and ctx["org"]["share_reason"]:
        rows.append(((("למה", "Why")), a["reason"]))
    for (h, e), v in rows:
        lines.append(f"{h if he else e}: {v}")
    lines += ["", (f"לפרטים ולסימון כטופלה: {DASH_URL}/#/alerts" if he else
                   f"Details and mark as handled: {DASH_URL}/#/alerts"), "",
              ("הקלטות ותמלולי שיחות אינם נשמרים ואינם נשלחים." if he else
               "Call recordings and transcripts are never stored or sent.")]
    return subject, "\n".join(lines)


def webhook_payload(ctx, delivery_id) -> dict:
    a, org = ctx["alert"], ctx["org"]
    base = {"delivery_id": delivery_id, "organization": {"id": org["id"], "name": org["name"]}}
    if a is None:
        return {"event": "test", **base}
    return {
        "event": "missed_scam_report" if a["status"] == "missed" else "scam_alert",
        **base,
        "alert": {
            "id": a["id"],
            "created_at": datetime.fromtimestamp(a["created_at"], TZ).isoformat(),
            "scam_type": a["scam_type"],
            "confidence": a["confidence"],
            "detected_by": source_kind(a["source"]),
            "reason": a["reason"] if org["share_reason"] else None,
            "caller": a["caller_masked"],
            "caller_hash": a["caller_hash"],
            "url": f"{DASH_URL}/#/alerts",
        },
        "member": ctx["member"],
    }


def sign(secret: str, timestamp: str, body: bytes) -> str:
    mac = hmac.new(secret.encode(), timestamp.encode() + b"." + body, hashlib.sha256).hexdigest()
    return f"sha256={mac}"


# ---------------------------------------------------------------------------
# Channels
# ---------------------------------------------------------------------------

class DeliveryError(Exception):
    def __init__(self, msg, permanent=False):
        super().__init__(msg)
        self.permanent = permanent


def check_public_url(url: str) -> tuple[str, int, str, str]:
    """Webhook URLs must be https and resolve only to public addresses (no SSRF into
    the server or the private network). Returns (host, port, vetted ip, path). The
    request then connects to that exact ip, so DNS can't switch it afterwards."""
    u = urllib.parse.urlsplit(url)
    if u.scheme != "https" or not u.hostname:
        raise DeliveryError("webhook must be an https:// URL", permanent=True)
    try:
        port = u.port or 443
    except ValueError:
        raise DeliveryError("bad webhook port", permanent=True)
    try:
        infos = socket.getaddrinfo(u.hostname, port, proto=socket.IPPROTO_TCP)
    except socket.gaierror:
        raise DeliveryError("webhook host not found")
    ips = [ipaddress.ip_address(i[4][0].split("%")[0]) for i in infos]
    if not ips or not all(ip.is_global for ip in ips):
        raise DeliveryError("webhook host is not a public address", permanent=True)
    path = (u.path or "/") + (f"?{u.query}" if u.query else "")
    return u.hostname, port, str(ips[0]), path


class _PinnedHTTPSConnection(http.client.HTTPSConnection):
    """HTTPS to a pre-checked IP; the certificate is still verified for the hostname."""

    def __init__(self, host, port, ip, **kw):
        super().__init__(host, port, **kw)
        self._ip = ip

    def connect(self):
        sock = socket.create_connection((self._ip, self.port), self.timeout)
        self.sock = self._context.wrap_socket(sock, server_hostname=self.host)


def send_webhook(url, secret, payload):
    host, port, ip, path = check_public_url(url)
    body = json.dumps(payload, ensure_ascii=False).encode()
    ts = str(int(time.time()))
    headers = {"Content-Type": "application/json", "User-Agent": "VocaGuard-Webhook/1",
               "X-VocaGuard-Event": payload["event"], "X-VocaGuard-Timestamp": ts,
               "X-VocaGuard-Signature": sign(secret or "", ts, body)}
    conn = _PinnedHTTPSConnection(host, port, ip, timeout=WEBHOOK_TIMEOUT_S,
                                  context=ssl.create_default_context())
    try:
        conn.request("POST", path, body=body, headers=headers)   # http.client never follows redirects
        resp = conn.getresponse()
        resp.read(65536)
        status = resp.status
    except (OSError, ssl.SSLError, http.client.HTTPException) as e:
        raise DeliveryError(type(e).__name__)
    finally:
        conn.close()
    if not 200 <= status < 300:
        raise DeliveryError(f"HTTP {status}", permanent=400 <= status < 500 and status not in (408, 429))


def smtp_config():
    try:
        with open(SMTP_CONFIG) as f:
            cfg = json.load(f)
        return cfg if cfg.get("host") and cfg.get("from") else None
    except (OSError, ValueError):
        return None


def send_email(to, subject, body):
    cfg = smtp_config()
    if not cfg:
        raise DeliveryError("email not configured", permanent=True)
    msg = EmailMessage()
    msg["Subject"] = subject
    msg["From"] = f'{cfg.get("from_name", "VocaGuard")} <{cfg["from"]}>'
    msg["To"] = to
    msg.set_content(body)
    try:
        with smtplib.SMTP(cfg["host"], int(cfg.get("port", 587)), timeout=15) as s:
            s.starttls(context=ssl.create_default_context())
            if cfg.get("username"):
                s.login(cfg["username"], cfg["password"])
            s.send_message(msg)
    except smtplib.SMTPRecipientsRefused:
        raise DeliveryError("address refused", permanent=True)
    except (smtplib.SMTPException, OSError) as e:
        raise DeliveryError(type(e).__name__)


def send_sms(to, body):
    import sms_sender
    try:
        sms_sender.send("+" + to.lstrip("+"), body)
    except Exception as e:   # TwilioRestException carries a code
        code = getattr(e, "code", None)
        raise DeliveryError(f"SMS {code or type(e).__name__}", permanent=code in (21211, 21610, 21614))


# ---------------------------------------------------------------------------
# Sending loop
# ---------------------------------------------------------------------------

def sms_sent_last_hour(conn, org_id, now) -> int:
    row = conn.execute(
        "SELECT COUNT(*) AS n FROM notify_deliveries d JOIN org_notify n ON n.id = d.notify_id "
        "WHERE d.org_id=? AND n.kind='sms' AND d.status='sent' AND d.sent_at > ?",
        (org_id, now - 3600)).fetchone()
    return row["n"] if isinstance(row, dict) else row[0]


def deliver(conn, d, r, channels) -> None:
    """Send delivery d to recipient r (dicts). Raises DeliveryError."""
    ctx = build_context(conn, d)
    if ctx["org"] is None or (d["alert_id"] is not None and ctx["alert"] is None):
        raise DeliveryError("alert or organization removed", permanent=True)
    if r["kind"] == "sms":
        if sms_sent_last_hour(conn, d["org_id"], time.time()) >= SMS_PER_ORG_HOUR:
            raise DeliveryError("SMS hourly limit reached", permanent=True)
        channels["sms"](r["target"], sms_text(ctx))
    elif r["kind"] == "email":
        channels["email"](r["target"], *email_text(ctx))
    elif r["kind"] == "webhook":
        channels["webhook"](r["target"], r["secret"], webhook_payload(ctx, d["id"]))
    else:
        raise DeliveryError("unknown channel", permanent=True)


def process_due(conn, now, channels=None, limit=20) -> int:
    channels = channels or {"sms": send_sms, "email": send_email, "webhook": send_webhook}
    prev, conn.row_factory = conn.row_factory, _dict_row
    try:
        due = conn.execute("SELECT * FROM notify_deliveries WHERE status='pending' AND next_at <= ? "
                           "ORDER BY next_at LIMIT ?", (now, limit)).fetchall()
        for d in due:
            r = conn.execute("SELECT * FROM org_notify WHERE id=?", (d["notify_id"],)).fetchone()
            attempts = d["attempts"] + 1
            try:
                if not r or not r["enabled"]:
                    raise DeliveryError("recipient removed or turned off", permanent=True)
                deliver(conn, d, r, channels)
            except DeliveryError as e:
                final = e.permanent or attempts >= MAX_ATTEMPTS
                conn.execute("UPDATE notify_deliveries SET attempts=?, status=?, next_at=?, error=? WHERE id=?",
                             (attempts, "failed" if final else "pending",
                              now + BACKOFF_S[min(attempts - 1, len(BACKOFF_S) - 1)], str(e)[:200], d["id"]))
                if r:
                    conn.execute("UPDATE org_notify SET last_status=?, last_at=? WHERE id=?",
                                 (f"error: {str(e)[:100]}", now, r["id"]))
                log.warning("delivery %s (%s %s) attempt %s failed: %s%s", d["id"], r and r["kind"],
                            r and r["id"], attempts, e, " (final)" if final else "")
            except Exception as e:   # bug, not a channel error: retry later, keep the loop alive
                conn.execute("UPDATE notify_deliveries SET attempts=?, next_at=?, error=? WHERE id=?",
                             (attempts, now + BACKOFF_S[-1], f"internal {type(e).__name__}",
                              d["id"]))
                log.exception("delivery %s: unexpected error", d["id"])
            else:
                conn.execute("UPDATE notify_deliveries SET attempts=?, status='sent', sent_at=?, error=NULL "
                             "WHERE id=?", (attempts, now, d["id"]))
                conn.execute("UPDATE org_notify SET last_status='ok', last_at=? WHERE id=?", (now, r["id"]))
                log.info("delivery %s sent (%s %s, alert %s)", d["id"], r["kind"], r["id"], d["alert_id"])
            conn.commit()
        return len(due)
    finally:
        conn.row_factory = prev


def main():
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    stop = []
    signal.signal(signal.SIGTERM, lambda *_: stop.append(1))
    conn = org_store.connect(DB_PATH)
    org_store.ensure_tables(conn)
    log.info("notifier started (email %s)", "configured" if smtp_config() else "not configured")
    while not stop:
        try:
            now = time.time()
            queue_new_alerts(conn, now)
            process_due(conn, now)
        except Exception:
            log.exception("notifier loop error")
            try:
                conn.rollback()
            except Exception:
                pass
        time.sleep(POLL_S)
    log.info("notifier stopped")


if __name__ == "__main__":
    main()
