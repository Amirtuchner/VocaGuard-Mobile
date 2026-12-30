#!/opt/vocaguard-venv/bin/python3
"""Lightweight pre-answer AGI: sends FCM incoming_call alert immediately.
   Includes the Asterisk channel name so the app can signal Accept via AMI.
   Also clears any stale PJSIP/vocaguard-* channels so the bridge can succeed.
   Reads ORIGINAL_CALLED (from REDIRECTING(from-num)) to identify which user
   the call was originally for, then looks up their FCM token from the DB.
"""
import sys, os, json, subprocess, re, sqlite3, time
import leave_survey
import sms_sender   # "VocaGuard" as sender for Israeli numbers, the Twilio number otherwise
import firebase_admin
from firebase_admin import credentials, messaging

SERVICE_ACCOUNT = "/opt/vocaguard/service-account.json"
FCM_TOKEN_FILE  = "/opt/vocaguard/fcm_token.txt"   # single-user fallback
DB_PATH         = "/opt/vocaguard/data/users.db"   # root:asterisk 0660 in a 2770 dir so AGI helpers (asterisk user) can write
NOTIFY_LOG      = "/var/log/vocaguard_notify.log"


def _log(msg: str):
    try:
        with open(NOTIFY_LOG, "a") as f:
            f.write(f"{time.strftime('%Y-%m-%d %H:%M:%S')} {msg}\n")
    except Exception:
        pass


def agi_init():
    agi_vars = {}
    while True:
        line = sys.stdin.readline()
        if line.strip() == "":
            break
        if ":" in line:
            key, _, value = line.partition(":")
            agi_vars[key.strip()] = value.strip()
    return agi_vars


def agi_get_variable(name: str) -> str:
    """Read a channel variable via the AGI GET VARIABLE command."""
    sys.stdout.write(f"GET VARIABLE {name}\n")
    sys.stdout.flush()
    response = sys.stdin.readline().strip()
    match = re.search(r'\((.+)\)', response)
    return match.group(1) if match else ""


def agi_set_variable(name: str, value: str):
    """Set a channel variable via the AGI SET VARIABLE command."""
    sys.stdout.write(f'SET VARIABLE {name} "{value}"\n')
    sys.stdout.flush()
    sys.stdin.readline()  # consume the AGI result line


def get_fcm_token_for_number(phone_number: str) -> str:
    """Look up FCM token by original called number (suffix match).
    DIDWW strips the country code prefix, so we match on trailing digits.
    Falls back to single-user token file.
    """
    # Digits only: a "+1..." or "tel:" style Diversion number would otherwise never
    # suffix-match the stored digits-only phone. Require 8+ digits so a short or
    # garbled value can't LIKE-match some other user's number.
    phone_number = re.sub(r"[^0-9]", "", phone_number or "")
    if len(phone_number) < 8:
        phone_number = ""
    if phone_number:
        try:
            conn = sqlite3.connect(DB_PATH, timeout=30)
            row = conn.execute(
                "SELECT fcm_token FROM users WHERE phone_number LIKE ?",
                (f"%{phone_number}",)
            ).fetchone()
            conn.close()
            if row and row[0]:
                _log(f"token source=DB for '{phone_number}' tail={row[0][-10:]}")
                return row[0]
            _log(f"token source=DB MISS for '{phone_number}'")
        except Exception as e:
            sys.stdout.write(f'VERBOSE "DB lookup warning: {e}" 1\n')
            sys.stdout.flush()
            _log(f"token DB error: {e}")
    else:
        _log("token: EMPTY diversion_number")
    # No single-user fallback file any more (2026-12-07): it held a long-dead token,
    # and pushing a call for an unknown number to whoever's token sat in it could
    # only misroute (a deleted user's stale forwarding hit it that day).
    return ""


DELETED_SMS_WINDOW = 30 * 86400   # matches token_server.DELETED_NUMBER_DAYS


def _handle_deleted_number(diversion_number: str, called_did: str) -> bool:
    """A forwarded call for nobody: is it a recently deleted account whose ##21#
    didn't take? If so, text them ONCE how to stop forwarding. True if it matched."""
    div = re.sub(r"[^0-9]", "", diversion_number or "")
    did = re.sub(r"[^0-9]", "", called_did or "")
    since = time.time() - DELETED_SMS_WINDOW
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        row = None
        if len(div) >= 8:
            row = conn.execute(
                "SELECT phone_number, sms_at FROM deleted_numbers "
                "WHERE phone_number LIKE ? AND deleted_at > ?",
                (f"%{div[-9:]}", since)).fetchone()
        if not row and did:
            # Dedicated DID, Diversion stripped: only trust a DID no one else claims.
            rows = conn.execute(
                "SELECT phone_number, sms_at FROM deleted_numbers "
                "WHERE replace(replace(did_number,'+',''),' ','') = ? AND deleted_at > ?",
                (did, since)).fetchall()
            row = rows[0] if len(rows) == 1 else None
        if not row:
            conn.close()
            return False
        phone, sms_at = row
        if not sms_at:
            conn.execute("UPDATE deleted_numbers SET sms_at=? WHERE phone_number=?",
                         (time.time(), phone))
            conn.commit()
        conn.close()
        _log(f"call for DELETED account …{phone[-4:]} sms_already={bool(sms_at)}")
        if not sms_at:
            _send_deleted_sms(phone)
        return True
    except Exception as e:
        _log(f"deleted-number check error: {e}")
        return False


def _send_deleted_sms(phone_digits: str):
    try:
        body = ("VocaGuard: your VocaGuard account was deleted, but your phone is still "
                "forwarding calls to VocaGuard, so callers can't reach you. To fix it, "
                "dial ##002# from your phone, or turn off Call forwarding in your "
                "phone's call settings.")
        sms = sms_sender.send(f"+{phone_digits}", body)
        _log(f"deleted-account SMS sent to …{phone_digits[-4:]} sid={sms.sid}")
    except Exception as e:
        _log(f"deleted-account SMS error: {e}")


def cleanup_stale_vocaguard_channels():
    """Hang up any lingering PJSIP/vocaguard_*-* channels before bridging a new call.

    Uses the Asterisk CLI (not AMI) — CoreShowChannels was silently returning
    "Permission denied" for the vocaguard-bridge AMI user regardless of granted
    read classes, so this safety net was never actually running. The AGI process
    runs as the asterisk OS user, which owns asterisk.ctl, so `asterisk -rx` works.
    """
    try:
        result = subprocess.run(
            ["asterisk", "-rx", "core show channels concise"],
            capture_output=True, text=True, timeout=5,
        )

        stale = []
        for line in result.stdout.splitlines():
            fields = line.split("!")
            if len(fields) < 5:
                continue
            channel, state = fields[0], fields[4]
            if not channel.startswith("PJSIP/vocaguard"):
                continue
            # Never kill a channel that is Up (actively bridged)
            if state == "Up":
                sys.stdout.write(f'VERBOSE "Skipping active channel {channel}" 1\n')
                sys.stdout.flush()
                continue
            stale.append(channel)

        for ch in stale:
            subprocess.run(
                ["asterisk", "-rx", f"channel request hangup {ch}"],
                capture_output=True, timeout=5,
            )

        if stale:
            sys.stdout.write(f'VERBOSE "Cleared {len(stale)} stale channel(s)" 1\n')
            sys.stdout.flush()
    except Exception as e:
        sys.stdout.write(f'VERBOSE "cleanup_stale warning: {e}" 1\n')
        sys.stdout.flush()


DEDUP_TTL = 120  # seconds — ignore duplicate FCMs for same caller within this window
DEDUP_DIR  = "/tmp/vg_dedup"


def _dedup_key(caller: str) -> str:
    import hashlib
    return os.path.join(DEDUP_DIR, "caller_" + hashlib.md5(caller.encode()).hexdigest())


def _is_duplicate(caller: str) -> bool:
    """Return True if this caller already triggered an FCM within DEDUP_TTL seconds."""
    if not caller:
        return False
    try:
        os.makedirs(DEDUP_DIR, exist_ok=True)
        key = _dedup_key(caller)
        if os.path.exists(key):
            age = time.time() - os.path.getmtime(key)
            if age < DEDUP_TTL:
                return True
        # Touch the file to mark this caller as recently notified
        open(key, "w").close()
    except Exception:
        pass
    return False


def get_token_by_did(called_did: str) -> str:
    """FCM token for the user whose DEDICATED DID was called ('+'/spaces/digits
    normalized). Returns '' unless exactly one user owns that DID. This is the robust
    multi-tenant key: the called number is always in the INVITE, unlike the Diversion
    header which some carriers strip entirely (2026-11-10)."""
    d = re.sub(r"[^0-9]", "", called_did or "")
    if not d:
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        # Claimants = current owner(s) + anyone just moved OFF this DID whose handset
        # may still forward here (prev_did). Route only when there is exactly one.
        rows = conn.execute(
            "SELECT phone_number, fcm_token, "
            "replace(replace(did_number,'+',''),' ','') = ?, COALESCE(did_acked,'') = ? FROM users "
            "WHERE replace(replace(did_number,'+',''),' ','') = ? "
            "OR replace(replace(prev_did,'+',''),' ','') = ?", (d, d, d, d)
        ).fetchall()
        token, clear_prev_for = "", None
        if len(rows) == 1 and rows[0][1]:
            phone, token, is_current, app_knows = rows[0]
            if is_current and app_knows:
                # A call arrived on their NEW DID (handset re-forwarded) AND their app
                # has the new DID (so it won't re-dial *21* to the old one) → the old
                # DID no longer needs to count them as a claimant.
                clear_prev_for = phone
            _log(f"token source=DEDICATED_DID did={d} tail={token[-10:]}")
        elif len(rows) > 1:
            _log(f"did={d} has {len(rows)} claimants -> Diversion fallback")
        # Bookkeeping writes are best-effort and must never cost us the routing
        # result above (e.g. DB not writable by the asterisk user).
        try:
            # Activity stamp: a released DID is only re-assigned after a quiet
            # period, so stale forwarding can't reach a new owner.
            conn.execute("UPDATE did_pool SET last_call_at=? WHERE did_number=?", (time.time(), d))
            if clear_prev_for:
                conn.execute("UPDATE users SET prev_did=NULL WHERE phone_number=? AND prev_did IS NOT NULL",
                             (clear_prev_for,))
            conn.commit()
        except Exception as e:
            _log(f"did bookkeeping write failed: {e}")
        conn.close()
        return token
    except Exception as e:
        _log(f"did lookup error: {e}")
    return ""


def _send_uninstall_sms(phone_digits: str, link: str | None = None):
    """One-time Twilio SMS telling the user their forwarding may still be live.
    Soft wording: an UNREGISTERED token USUALLY means uninstall, but can also be
    a stale token on an installed app (the app re-registers on token rotation,
    which clears the flag server-side)."""
    try:
        body = leave_survey.sms_body(link)
        sms = sms_sender.send(f"+{phone_digits}", body)
        _log(f"uninstall SMS sent to +{phone_digits} survey={bool(link)} sid={sms.sid}")
    except Exception as e:
        _log(f"uninstall SMS error: {e}")


def _handle_dead_token(token: str):
    """FCM bounced UNREGISTERED → the app was uninstalled (or its token revoked).
    Mark the user (uninstalled_at) and SMS them ONCE about stale *21* forwarding.
    /register and /register-token clear the flag, so a reinstall or an in-place
    token rotation re-arms the notification for a future real uninstall."""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        cols = [r[1] for r in conn.execute("PRAGMA table_info(users)").fetchall()]
        if "uninstalled_at" not in cols:
            conn.execute("ALTER TABLE users ADD COLUMN uninstalled_at REAL")
            conn.commit()
        row = conn.execute(
            "SELECT phone_number, uninstalled_at FROM users WHERE fcm_token=?",
            (token,)
        ).fetchone()
        if row and not row[1]:
            conn.execute(
                "UPDATE users SET uninstalled_at=? WHERE fcm_token=?",
                (time.time(), token)
            )
            try:
                link = leave_survey.new_link(conn, row[0])   # "why did you leave?"
            except Exception as e:
                _log(f"leave survey link error: {e}")
                link = None
            conn.commit()
            conn.close()
            _send_uninstall_sms(row[0], link)
        else:
            conn.close()
    except Exception as e:
        _log(f"dead-token handling error: {e}")


def _record_call_channel(channel: str, token: str):
    """Remember who this call was pushed to: token_server only lets that user
    accept or hang up the channel (security audit 2026-11-23, finding 5)."""
    if not channel:
        return
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        row = conn.execute("SELECT phone_number FROM users WHERE fcm_token=?", (token,)).fetchone()
        conn.execute("DELETE FROM call_channels WHERE created_at < ?", (time.time() - 86400,))
        conn.execute(
            "INSERT OR REPLACE INTO call_channels (channel, phone_number, fcm_token, created_at) "
            "VALUES (?, ?, ?, ?)", (channel, row[0] if row else None, token, time.time()))
        conn.commit()
        conn.close()
    except Exception as e:
        _log(f"call_channels write failed: {e}")


CALL_EVENTS_DAYS = 90


def _track_push(channel: str, token: str, called_did: str, status: str):
    """Call-delivery tracking: one call_events row per forwarded call (no caller
    number). Best-effort — must never affect routing. See token_server.init_db."""
    if not channel:
        return
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        row = conn.execute("SELECT phone_number FROM users WHERE fcm_token=?",
                           (token,)).fetchone() if token else None
        conn.execute("DELETE FROM call_events WHERE pushed_at < ?",
                     (time.time() - CALL_EVENTS_DAYS * 86400,))
        # Asterisk channel names restart at -00000000 after every Asterisk restart,
        # so a new call can reuse an old call's name. A row older than an hour is a
        # different call: drop it, or INSERT OR IGNORE would silently skip this one
        # and its acks would stamp the old row (seen 2026-12-09 after an apt restart).
        conn.execute("DELETE FROM call_events WHERE channel=? AND pushed_at < ?",
                     (channel, time.time() - 3600))
        conn.execute(
            "INSERT OR IGNORE INTO call_events (channel, phone_number, called_did, pushed_at, push_status) "
            "VALUES (?, ?, ?, ?, ?)",
            (channel, row[0] if row else None, re.sub(r"[^0-9]", "", called_did or ""),
             time.time(), status))
        conn.commit()
        conn.close()
    except Exception as e:
        _log(f"call_events write failed: {e}")


def _pushed_did(channel: str) -> str:
    """The DID this channel's incoming_call push was sent for (from call_events)."""
    if not channel:
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        row = conn.execute("SELECT called_did FROM call_events WHERE channel=?",
                           (channel,)).fetchone()
        conn.close()
        return (row[0] or "") if row else ""
    except Exception as e:
        _log(f"call_events DID lookup failed: {e}")
        return ""


def _track_stamp(channel: str, column: str):
    """Stamp cancelled_at / ended_at on this call's call_events row."""
    if not channel or column not in ("cancelled_at", "ended_at"):
        return
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        conn.execute(f"UPDATE call_events SET {column}=COALESCE({column}, ?) WHERE channel=?",
                     (time.time(), channel))
        conn.commit()
        conn.close()
    except Exception as e:
        _log(f"call_events {column} write failed: {e}")


def send_fcm(diversion_number: str, data: dict, called_did: str = "") -> str:
    """Send the push. Returns 'sent', 'dead_token' (UNREGISTERED — app gone),
    'no_token' or 'error' so main() can fail-fast the dialplan."""
    status, token = _send_fcm(diversion_number, data, called_did)
    if data.get("type") == "incoming_call":
        _track_push(data.get("asterisk_channel", ""), token, called_did, status)
    return status


# 2026-12-30: a ring push that can't be delivered within the ring window is useless,
# and delivered late it rang a call that had ended 28 min earlier (Xiaomi user …9799,
# phone asleep, FCM default TTL = 4 weeks). FCM now drops it after 90 s; the
# missed-call SMS / call_cancelled push cover the miss. Other types keep the default.
INCOMING_CALL_TTL = 90  # seconds: 60 s ring window + slack


def _android_config(data: dict) -> "messaging.AndroidConfig":
    if data.get("type") == "incoming_call":
        return messaging.AndroidConfig(priority="high", ttl=INCOMING_CALL_TTL)
    return messaging.AndroidConfig(priority="high")


def _send_fcm(diversion_number: str, data: dict, called_did: str) -> tuple[str, str]:
    """send_fcm's worker: returns (status, token it resolved — '' if none)."""
    token = ""
    try:
        cred = credentials.Certificate(SERVICE_ACCOUNT)
        firebase_admin.initialize_app(cred)

        # Prefer the dedicated-DID tenant key; fall back to the Diversion header.
        token = get_token_by_did(called_did) or get_fcm_token_for_number(diversion_number)
        if not token:
            _log("FCM NOT sent: no token")
            if data.get("type") == "incoming_call":
                _handle_deleted_number(diversion_number, called_did)
            return "no_token", ""
        if diversion_number:
            data["diversion_number"] = diversion_number
        msg = messaging.Message(
            data=data,
            android=_android_config(data),
            token=token,
        )
        try:
            r = messaging.send(msg)
            _log(f"FCM sent type={data.get('type')} tail={token[-10:]} id={r}")
            if data.get("type") == "incoming_call":
                _record_call_channel(data.get("asterisk_channel", ""), token)
            return "sent", token
        except messaging.UnregisteredError:
            _log(f"FCM UNREGISTERED tail={token[-10:]} — app likely uninstalled")
            _handle_dead_token(token)
            return "dead_token", token
    except Exception as e:
        sys.stdout.write(f'VERBOSE "FCM notify error: {e}" 1\n')
        sys.stdout.flush()
        _log(f"FCM send error: {e}")
        return "error", token


# ---------------------------------------------------------------------------
# Delivery watcher (2026-12-07): resend the push if the app doesn't ack it, and
# text the user about a missed call that never reached the app.
# ---------------------------------------------------------------------------

RESEND_AFTER      = (6, 20)    # seconds after the push: resend if still not received
LATE_ACK_GRACE    = 30         # judge "never reached the app" no earlier than this
WATCH_MAX_SECONDS = 15 * 60    # give up watching a call after this long
MISSED_SMS_PER_DAY = 3         # per user; caps cost if something breaks systematically


def _watch_row(conn, channel):
    conn.row_factory = sqlite3.Row
    return conn.execute("SELECT * FROM call_events WHERE channel=?", (channel,)).fetchone()


def _app_acks_calls(conn, phone: str) -> bool:
    """Only builds with call acks (1.0.35+) can be judged: older apps never send
    'received', so every call would look undelivered."""
    return conn.execute("SELECT 1 FROM call_events WHERE phone_number=? AND received_at IS NOT NULL "
                        "LIMIT 1", (phone,)).fetchone() is not None


def _reached_app(row) -> bool:
    return bool(row["received_at"] or row["shown_at"] or row["busy_at"]
                or row["declined_at"] or row["accepted_at"])


def _format_caller(caller: str) -> str:
    d = re.sub(r"[^0-9]", "", caller or "")
    if not d or set(d) == {"0"}:
        return "a private number"
    if d.startswith("972") and len(d) >= 11:
        d = "0" + d[3:]
    if d.startswith("05") and len(d) == 10:
        return f"{d[:3]}-{d[3:6]}-{d[6:]}"
    return d if d.startswith("0") else "+" + d


def _local_time(phone_digits: str, ts: float) -> str:
    """' at 14:02' in the user's zone — Israeli numbers only (a US number could be
    in any of several zones, so it gets no time rather than a wrong one)."""
    if not phone_digits.startswith("972"):
        return ""
    try:
        from datetime import datetime
        from zoneinfo import ZoneInfo
        return " at " + datetime.fromtimestamp(ts, ZoneInfo("Asia/Jerusalem")).strftime("%H:%M")
    except Exception:
        return ""


def _send_missed_sms(phone_digits: str, caller: str, pushed_at: float) -> bool:
    try:
        body = (f"VocaGuard: you missed a call from {_format_caller(caller)}{_local_time(phone_digits, pushed_at)}. "
                "It couldn't reach the VocaGuard app on your phone. "
                "Please open VocaGuard so your calls ring again.")
        sms = sms_sender.send(f"+{phone_digits}", body)
        _log(f"missed-call SMS sent to +{phone_digits[:5]}… sid={sms.sid}")
        return True
    except Exception as e:
        _log(f"missed-call SMS error: {e}")
        return False


def _resend_push(conn, row, caller: str, diversion_number: str) -> bool:
    tok = conn.execute("SELECT fcm_token FROM users WHERE phone_number=?",
                       (row["phone_number"],)).fetchone()
    if not tok or not tok[0]:
        return False
    data = {"type": "incoming_call", "caller_number": caller,
            "asterisk_channel": row["channel"], "resend": "1"}
    if diversion_number:
        data["diversion_number"] = diversion_number
    try:
        if not firebase_admin._apps:
            firebase_admin.initialize_app(credentials.Certificate(SERVICE_ACCOUNT))
        r = messaging.send(messaging.Message(data=data, token=tok[0],
                                             android=_android_config(data)))
        _log(f"FCM RESENT channel={row['channel']} tail={tok[0][-10:]} id={r}")
        return True
    except Exception as e:
        _log(f"FCM resend error channel={row['channel']}: {e}")
        return False


def watch_delivery(channel: str, caller: str, diversion_number: str):
    """Runs detached after an incoming_call push: resend if the app hasn't acked,
    and SMS the user if the call ended without ever reaching the app."""
    start = time.time()
    resends_done = 0
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        row = _watch_row(conn, channel)
        if not row or not row["phone_number"] or not _app_acks_calls(conn, row["phone_number"]):
            conn.close()
            return
        while time.time() - start < WATCH_MAX_SECONDS:
            time.sleep(2 if time.time() - start < 40 else 10)
            row = _watch_row(conn, channel)
            if not row:
                break
            if _reached_app(row):
                break                                  # delivered: nothing to do
            age = time.time() - row["pushed_at"]
            over = row["cancelled_at"] or row["ended_at"]
            if (not over and resends_done < len(RESEND_AFTER)
                    and age >= RESEND_AFTER[resends_done]):
                resends_done += 1
                if _resend_push(conn, row, caller, diversion_number):
                    conn.execute("UPDATE call_events SET resends=COALESCE(resends,0)+1 WHERE channel=?",
                                 (channel,))
                    conn.commit()
            if over and age >= LATE_ACK_GRACE:
                # Call is over and the app never acked it: the user missed it silently.
                sent_today = conn.execute(
                    "SELECT COUNT(*) FROM call_events WHERE phone_number=? AND sms_at > ?",
                    (row["phone_number"], time.time() - 86400)).fetchone()[0]
                if sent_today >= MISSED_SMS_PER_DAY:
                    _log(f"missed-call SMS skipped (daily cap) channel={channel}")
                elif _send_missed_sms(row["phone_number"], caller, row["pushed_at"]):
                    conn.execute("UPDATE call_events SET sms_at=? WHERE channel=?",
                                 (time.time(), channel))
                    conn.commit()
                break
        conn.close()
    except Exception as e:
        _log(f"delivery watcher error channel={channel}: {e}")


def _start_watcher(channel: str, caller: str, diversion_number: str):
    """Detach the watcher so the AGI returns at once (the dialplan must not wait)."""
    try:
        subprocess.Popen(
            [sys.executable, os.path.abspath(__file__), "watch", channel, caller, diversion_number],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            close_fds=True, start_new_session=True)
    except Exception as e:
        _log(f"could not start delivery watcher: {e}")


# Cross-user caller spread (2026-12-13): a number that rings several different
# VocaGuard users within a day is almost always a robocall / scam campaign. We keep
# only a keyed hash of the caller and of the user (no numbers), for 48 h.
SPREAD_KEY_FILE = "/opt/vocaguard/verify_hmac.key"
SPREAD_WINDOW_S = 24 * 3600
SPREAD_ALERT    = 3     # distinct users in the window → warn on the ring screen


def _caller_spread(caller: str, user_key: str) -> int:
    """Record this call and return how many distinct users this caller rang in the
    last SPREAD_WINDOW_S (this one included). 0 if unknown / on any error."""
    digits = re.sub(r"[^0-9]", "", caller or "")
    if len(digits) < 7 or not user_key:
        return 0
    try:
        import hmac, hashlib
        with open(SPREAD_KEY_FILE, "rb") as f:
            key = f.read().strip()
        h = lambda kind, v: hmac.new(key, f"{kind}|{v}".encode(), hashlib.sha256).hexdigest()[:24]
        ch, uh, now = h("caller", digits[-9:]), h("user", user_key), time.time()
        conn = sqlite3.connect(DB_PATH, timeout=30)
        conn.execute("CREATE TABLE IF NOT EXISTS caller_spread (caller_hash TEXT, user_hash TEXT, "
                     "ts REAL, PRIMARY KEY (caller_hash, user_hash))")
        conn.execute("DELETE FROM caller_spread WHERE ts < ?", (now - 2 * SPREAD_WINDOW_S,))
        conn.execute("INSERT OR REPLACE INTO caller_spread VALUES (?, ?, ?)", (ch, uh, now))
        n = conn.execute("SELECT COUNT(*) FROM caller_spread WHERE caller_hash=? AND ts > ?",
                         (ch, now - SPREAD_WINDOW_S)).fetchone()[0]
        conn.commit()
        conn.close()
        return n
    except Exception as e:
        _log(f"caller_spread failed: {e}")
        return 0


def main():
    agi_vars = agi_init()
    caller  = agi_vars.get("agi_callerid", "")
    channel = agi_vars.get("agi_channel", "")
    # "cancel" mode: invoked from the h extension when the caller leg hung up
    # before the user accepted — tells the app to stop ringing.
    mode = (sys.argv[1] if len(sys.argv) > 1 else agi_vars.get("agi_arg_1", "")).strip()

    # Read original called number (set in extensions.conf from REDIRECTING(from-num))
    diversion_number = agi_get_variable("ORIGINAL_CALLED")
    # The DID that was actually dialed (always present) — the robust tenant key for
    # users on a dedicated DID. Falls back to the Diversion header for shared-DID users.
    called_did = agi_vars.get("agi_extension", "")
    _log(f"CALL mode='{mode}' caller='{caller}' channel='{channel}' called_did='{called_did}' ORIGINAL_CALLED='{diversion_number}'")

    if mode == "ended":
        _track_stamp(channel, "ended_at")
        # An accepted call is over: the same caller calling again is a new call,
        # not a DIDWW retry, so it must ring.
        try:
            os.remove(_dedup_key(caller))
        except OSError:
            pass
        return

    if mode == "cancel":
        _track_stamp(channel, "cancelled_at")
        # The h extension runs with agi_extension='h', so the dialled DID is lost.
        # Users on a dedicated DID have no Diversion either, so without the DID
        # there was no token and the cancel never reached the app: it kept ringing
        # after the caller hung up, and the next call didn't ring (2026-12-17).
        # Take the DID recorded with this call's incoming push instead.
        if not re.sub(r"[^0-9]", "", called_did or ""):
            called_did = _pushed_did(channel) or called_did
        send_fcm(diversion_number, {
            "type":             "call_cancelled",
            "caller_number":    caller,
            "asterisk_channel": channel,
        }, called_did=called_did)
        # Clear the dedup marker so the same caller ringing back within
        # DEDUP_TTL gets a fresh incoming_call FCM instead of silence.
        try:
            os.remove(_dedup_key(caller))
        except OSError:
            pass
        return

    # Deduplicate: if same caller was notified recently, skip FCM (DIDWW/Twilio retry)
    if _is_duplicate(caller):
        sys.stdout.write(f'VERBOSE "Duplicate FCM suppressed for {caller}" 1\n')
        sys.stdout.flush()
        return

    cleanup_stale_vocaguard_channels()

    push = {
        "type":             "incoming_call",
        "caller_number":    caller,
        "asterisk_channel": channel,
    }
    spread = _caller_spread(caller, re.sub(r"[^0-9]", "", diversion_number or "")[-9:]
                            or re.sub(r"[^0-9]", "", called_did or ""))
    if spread >= SPREAD_ALERT:
        push["caller_spread"] = str(spread)   # app: "called many VocaGuard users today"
        _log(f"caller spread: {spread} users in 24 h")
    status = send_fcm(diversion_number, push, called_did=called_did)

    if status == "sent":
        _start_watcher(channel, caller, diversion_number)

    if status in ("dead_token", "no_token"):
        # no_token: no account for this number (e.g. deleted, and its ##21# didn't
        # take). Same fail-fast as before, when such calls hit the dead fallback token.
        # dead_token: app is gone — nobody can ever accept. Tell the dialplan to fail fast
        # (answer briefly + hang up) instead of fake-ringing the caller for 60s;
        # the short answered call makes the carrier drop the stale *21* rule.
        agi_set_variable("VG_DEAD_TOKEN", "1")
        # Clear the dedup marker so retries/next calls re-detect and fail fast too.
        try:
            os.remove(_dedup_key(caller))
        except OSError:
            pass


if __name__ == "__main__":
    if len(sys.argv) >= 3 and sys.argv[1] == "watch":
        watch_delivery(sys.argv[2], sys.argv[3] if len(sys.argv) > 3 else "",
                       sys.argv[4] if len(sys.argv) > 4 else "")
    else:
        main()
