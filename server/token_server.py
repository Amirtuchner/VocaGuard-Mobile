#!/opt/vocaguard-venv/bin/python3
"""HTTPS server on port 443.

Endpoints:
  POST /register          — register a new user (phone_number + fcm_token)
                            returns {sip_extension, sip_password, did_number}
  POST /register-token    — update FCM token for an existing user
                            body: JSON {phone_number, fcm_token}
  POST /verify-number/start — start CLI-capture number detection
                            body: JSON {fcm_token} → {verify_number, code, ttl}
  POST /accept-call       — AMI bridge: {channel, caller, phone_number}
  POST /hangup            — AMI hangup: {channel, phone_number}
"""
import os, ssl, json, re, socket, logging, sqlite3, secrets, subprocess, threading, time
import leave_survey
import org_store     # organizations (B2B seats), alert history
import sms_sender   # "VocaGuard" as sender for Israeli numbers, the Twilio number otherwise
from http.server import HTTPServer, BaseHTTPRequestHandler
from socketserver import ThreadingMixIn

# ---------------------------------------------------------------------------
# Paths / constants
# ---------------------------------------------------------------------------
SECRET_FILE      = "/opt/vocaguard/token_server_secret.txt"
AMI_SECRET_FILE  = "/opt/vocaguard/ami_secret.txt"
CERT_FILE        = "/opt/vocaguard/server.crt"
KEY_FILE         = "/opt/vocaguard/server.key"
# Domain cert (Let's Encrypt) served via SNI to clients that connect by
# hostname; clients connecting by bare IP still get the self-signed cert
# above, which old app builds pin. See __main__ TLS setup.
API_DOMAIN       = "api.vocaguard.com"
LE_CERT_FILE     = "/etc/letsencrypt/live/api.vocaguard.com/fullchain.pem"
LE_KEY_FILE      = "/etc/letsencrypt/live/api.vocaguard.com/privkey.pem"
# Organization dashboard (2026-12-14): a separate service on localhost; this server
# owns port 443, so it terminates TLS for DASH_DOMAIN and forwards the requests.
DASH_DOMAIN      = "dashboard.vocaguard.com"
DASH_CERT_FILE   = "/etc/letsencrypt/live/dashboard.vocaguard.com/fullchain.pem"
DASH_KEY_FILE    = "/etc/letsencrypt/live/dashboard.vocaguard.com/privkey.pem"
# Demo copy of the dashboard (sample data, reseeded nightly) for prospects.
DEMO_DOMAIN      = "demo.vocaguard.com"
DEMO_CERT_FILE   = "/etc/letsencrypt/live/demo.vocaguard.com/fullchain.pem"
DEMO_KEY_FILE    = "/etc/letsencrypt/live/demo.vocaguard.com/privkey.pem"
DASH_UPSTREAMS   = {DASH_DOMAIN: ("127.0.0.1", 8100), DEMO_DOMAIN: ("127.0.0.1", 8101)}
DASH_MAX_BODY    = 256 * 1024
# Request headers passed to the dashboard (nothing else, e.g. no Authorization).
DASH_FWD_HEADERS = ("Content-Type", "Cookie", "Accept", "Accept-Language", "X-VG-Dash",
                    "User-Agent", "If-None-Match", "If-Modified-Since")
DASH_HOP_HEADERS = {"connection", "keep-alive", "transfer-encoding", "content-length",
                    "server", "date", "upgrade", "proxy-authenticate", "trailer"}
TOKEN_FILE       = "/opt/vocaguard/fcm_token.txt"  # single-user fallback
DB_PATH          = "/opt/vocaguard/data/users.db"   # root:asterisk 0660 in a 2770 dir so AGI helpers (asterisk user) can write
PJSIP_USERS_FILE = "/etc/asterisk/pjsip_users.conf"
DID_NUMBER       = "+97233741493"
# Shared DIDWW number for US/Canada (+1) users: forwarding to the Israeli DID is
# an international forward, which most US carriers block or bill (2026-11-24).
US_DID_NUMBER    = "+13373828491"
_DID_CC = "972"

def _normalize_phone(number: str) -> str:
    # Digits only: also drops "(", ")", "." and invisible bidi marks that Hebrew
    # keyboards/RTL text fields can insert.
    n = re.sub(r"[^0-9]", "", number or "")
    if n.startswith("00"):
        n = n[2:]
    if n.startswith("0") and not n.startswith(_DID_CC):
        n = _DID_CC + n[1:]
    # "+972 052…" — users follow the "include your country code" hint but keep the
    # trunk 0, which produced rows like 9720523624141 that match no forwarded call.
    if n.startswith(_DID_CC + "0"):
        n = _DID_CC + n[len(_DID_CC) + 1:]
    # US/Canada number typed without the country code, e.g. "(555) 123-4567". The
    # carrier's Diversion header carries the leading 1, so without it incoming
    # calls never match the user. NANP area codes and exchanges start with 2-9.
    if _NANP10_RE.match(n):
        n = "1" + n
    return n


_NANP10_RE = re.compile(r"^[2-9]\d{2}[2-9]\d{6}$")
_NANP_RE   = re.compile(r"^1[2-9]\d{2}[2-9]\d{6}$")


def _shared_did_for(phone: str) -> str:
    """Shared forwarding DID for a normalized phone: the US number for +1 users,
    the Israeli one for everyone else."""
    return US_DID_NUMBER if _NANP_RE.match(phone) else DID_NUMBER


_IL_MOBILE_RE = re.compile(r"^9725\d{8}$")

def _is_il_mobile(phone: str) -> bool:
    """True for a well-formed Israeli mobile (972 5X XXX XXXX). Dedicated DIDs are
    Israeli and only Israeli carriers forward to them, so anything else — mistyped
    numbers, foreign numbers, and the junk Google Play's pre-launch robots type into
    the phone field after every upload — stays on the shared DID instead of using
    up the pool (and skips the paid Twilio carrier lookup)."""
    return bool(_IL_MOBILE_RE.match(phone))

AMI_HOST = "127.0.0.1"
AMI_PORT = 5038
AMI_USER = "vocaguard-bridge"

LOG_FILE = "/var/log/vocaguard_token.log"
logging.basicConfig(
    filename=LOG_FILE,
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s",
)
log = logging.getLogger("token_server")
# The Twilio SDK logs every request's full URL/headers/body at INFO (phone numbers,
# SMS text). Our own log lines already record what matters.
logging.getLogger("twilio").setLevel(logging.WARNING)

# \Z, not $: "$" also matches before a trailing "\n", which would let a newline
# through into the AMI text protocol.
_CHANNEL_RE = re.compile(r"^PJSIP/[A-Za-z0-9_\-]{1,80}\Z")


def _safe_callerid(value) -> str:
    """Caller/phone values that end up in AMI action text, in the dialplan, and in
    a System() shell command. Keep only [0-9A-Za-z+] (numbers, "+", and words like
    "anonymous"), so CRLF/AMI-header injection and shell metacharacters can't get
    through (security audit 2026-11-23, finding 2)."""
    return re.sub(r"[^0-9A-Za-z+]", "", str(value or ""))[:32]


# Caregiver SMS/call alerts go out from VocaGuard's own Twilio number and cost
# money per message, so they're capped per destination and globally (audit
# finding 4). Real use is a handful per month.
_ALERT_PER_DEST_LIMIT = 3       # per destination number per hour
_ALERT_GLOBAL_LIMIT   = 40      # across all numbers per day
_alert_log: list[tuple[float, str]] = []   # (time.time(), "sms:<dest>" / "call:<dest>")
_alert_lock = threading.Lock()


def _alert_allowed(kind: str, dest: str) -> bool:
    now = time.time()
    key = f"{kind}:{dest}"
    with _alert_lock:
        _alert_log[:] = [(t, k) for t, k in _alert_log if now - t < 86400]
        if len(_alert_log) >= _ALERT_GLOBAL_LIMIT:
            return False
        if sum(1 for t, k in _alert_log if k == key and now - t < 3600) >= _ALERT_PER_DEST_LIMIT:
            return False
        _alert_log.append((now, key))
        return True


def _caregiver_dest(raw: str) -> str | None:
    """E.164 destination for a caregiver alert, or None if it isn't a plausible
    phone number (8–15 digits, not a short code / premium-looking garbage)."""
    n = _normalize_phone(raw)
    if not re.fullmatch(r"[1-9]\d{7,14}", n):
        return None
    return "+" + n


_URL_RE = re.compile(r"(https?:|www\.|://|\b[a-z0-9-]+\.(com|net|org|io|ly|me|co|info|xyz|link|app)\b)", re.I)

with open(SECRET_FILE) as f:
    EXPECTED_SECRET = f.read().strip()

with open(AMI_SECRET_FILE) as f:
    AMI_SECRET = f.read().strip()

with open("/opt/vocaguard/twilio_sid.txt") as f:
    TWILIO_SID = f.read().strip()
with open("/opt/vocaguard/twilio_token.txt") as f:
    TWILIO_TOKEN = f.read().strip()
with open("/opt/vocaguard/twilio_number.txt") as f:
    TWILIO_NUMBER = f.read().strip()

# ---------------------------------------------------------------------------
# SQLite user database
# ---------------------------------------------------------------------------

def db_connect():
    """Open a SQLite connection tuned for the threaded server.

    The HTTP server is a ThreadingMixIn, so each request runs on its own thread
    with its own connection. Plain sqlite3.connect() has a 0-length busy timeout,
    so any concurrent write returned "database is locked" (HTTP 500) immediately —
    which broke /register. A busy_timeout makes writers wait for the lock instead
    of failing. NOTE: do NOT enable WAL here — the AGI helpers (notify_incoming.py,
    scam_detector_bg.py) run as the 'asterisk' user with read-only access to the
    root-owned users.db, and WAL requires write access to the -shm/-wal files even
    for readers, which breaks their token lookups. Rollback-journal mode lets those
    read-only SELECTs work; busy_timeout alone prevents the lock errors.
    """
    conn = sqlite3.connect(DB_PATH, timeout=30)
    conn.execute("PRAGMA busy_timeout=30000")
    return conn


def init_db():
    conn = db_connect()
    conn.execute("""
        CREATE TABLE IF NOT EXISTS users (
            id             INTEGER PRIMARY KEY AUTOINCREMENT,
            phone_number   TEXT    UNIQUE NOT NULL,
            fcm_token      TEXT,
            sip_extension  TEXT    UNIQUE NOT NULL,
            sip_password   TEXT    NOT NULL,
            created_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP
        )
    """)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS community_blocklist (
            id             INTEGER PRIMARY KEY AUTOINCREMENT,
            phone_number   TEXT    NOT NULL,
            scam_type      TEXT    NOT NULL DEFAULT 'UNKNOWN',
            reported_by    TEXT    DEFAULT '',
            report_count   INTEGER DEFAULT 1,
            created_at     TIMESTAMP DEFAULT CURRENT_TIMESTAMP,
            UNIQUE(phone_number)
        )
    """)
    # Scam-link reports from users ("Report as scam" on a link warning). One row per
    # (domain, reporter); the reporter is a keyed hash, never the phone number, so the
    # table holds no personal data. A domain is treated as dangerous once
    # LINK_REPORTS_NEEDED different users reported it (see community_link_reports).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS community_links (
            domain       TEXT NOT NULL,
            reporter     TEXT NOT NULL,
            created_at   REAL NOT NULL,
            UNIQUE(domain, reporter)
        )
    """)
    # Pending number-verification sessions: the onboarding "detect my number" flow.
    # The app POSTs its fcm_token, we return a short numeric nonce; the app places a
    # call to our DID and sends the nonce as DTMF. verify_number.py (run by Asterisk)
    # reads this table to map nonce -> fcm_token, grabs the caller's ANI (the user's
    # real number) and pushes it back. created_at is time.time() (REAL) for TTL purge.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS verify_sessions (
            code         TEXT    PRIMARY KEY,
            fcm_token    TEXT    NOT NULL,
            created_at   REAL    NOT NULL
        )
    """)
    # Per-user dedicated DID (robust multi-tenant routing). A user with a dedicated
    # DID is identified by the CALLED number (always present in the INVITE To:),
    # instead of the SIP Diversion header — which some carriers strip entirely,
    # breaking tenant routing (observed 2026-11-10: a forwarded call arrived with no
    # Diversion/History-Info at all). did_number NULL = user is on the shared DID and
    # routing falls back to Diversion (unchanged legacy behavior). did_pool holds spare
    # dedicated DIDs (bought in DIDWW, pointed at the trunk) waiting to be assigned.
    _cols = [r[1] for r in conn.execute("PRAGMA table_info(users)").fetchall()]
    if "did_number" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN did_number TEXT")
    # Set (epoch) by notify_incoming.py when this user's FCM push bounces
    # UNREGISTERED (app uninstalled) — gates the one-time "cancel your call
    # forwarding" SMS. Cleared by /register and /register-token (reinstall or
    # in-place token rotation).
    if "uninstalled_at" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN uninstalled_at REAL")
    # DID the user was moved OFF. Their handset may still forward there until it
    # re-dials *21* to the new DID, so routing treats them as a claimant of BOTH
    # (ambiguous → Diversion fallback) instead of handing those calls to whoever
    # else owns the old DID. Cleared when a call arrives on the new DID.
    if "prev_did" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN prev_did TEXT")
    # Set by did_maintenance.py's daily FCM dry-run when the token is dead. Separate
    # from uninstalled_at so it doesn't suppress the call-time uninstall SMS.
    if "token_dead_at" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN token_dead_at REAL")
    # Cached Twilio carrier lookup: 1 = sends Diversion (shared DID ok), 0 = not.
    # The app re-registers daily, so uncached lookups would cost per user per day.
    if "carrier_safe" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN carrier_safe INTEGER")
    # DID (digits) the APP last received from /register. A user moved server-side
    # (e.g. by SMS) still runs an app that stores — and may re-dial *21* to — the old
    # DID, so prev_did is only cleared once did_acked == did_number.
    if "did_acked" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN did_acked TEXT")
    # SHA-256 (hex) of the per-device auth token issued by /register once the number
    # is proven (security audit 2026-11-23, findings 1/3/5). NULL = legacy account
    # from an app build that predates per-user auth.
    if "auth_hash" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN auth_hash TEXT")
    # Epoch of the user's last authorized request (register, token refresh, call
    # accept, link check, ...). Used for DAU/WAU counts; see touch_last_seen().
    if "last_seen" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN last_seen REAL")
    # The language the user picked in the app (he/ru/ar/en, 2026-12-13). The call
    # detector uses it for live transcription and as the default call language.
    if "language" not in _cols:
        conn.execute("ALTER TABLE users ADD COLUMN language TEXT")
    # Pending SMS verification codes (manual number entry / re-claiming an account).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS sms_codes (
            phone_number TEXT PRIMARY KEY,
            code_hash    TEXT NOT NULL,
            fcm_token    TEXT NOT NULL,
            created_at   REAL NOT NULL,
            attempts     INTEGER NOT NULL DEFAULT 0
        )
    """)
    # Free-trial memory for DELETED accounts: a keyed hash of the phone number (not
    # reversible without the server key) and when their first trial started, so
    # "delete account → sign up again" can't restart the 30-day trial. Kept
    # TRIAL_HISTORY_DAYS after deletion (privacy policy §5).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS trial_history (
            phone_hash       TEXT PRIMARY KEY,
            trial_started_at TEXT NOT NULL,
            deleted_at       REAL NOT NULL
        )
    """)
    # One-time fresh trials granted by the admin (e.g. a "come back" invitation to
    # people who left). The grant is used on the user's next /register: their trial
    # restarts from that moment, so they get the full TRIAL_DAYS from the day they return.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS trial_grants (
            phone_number TEXT PRIMARY KEY,
            granted_at   REAL NOT NULL,
            used_at      REAL
        )
    """)
    # Which user each incoming_call push went to (written by notify_incoming.py), so
    # /accept-call and /hangup only act on the caller's own calls.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS call_channels (
            channel      TEXT PRIMARY KEY,
            phone_number TEXT,
            fcm_token    TEXT,
            created_at   REAL NOT NULL
        )
    """)
    # Call-delivery tracking (2026-12-07): one row per forwarded call, so we can see
    # (resends / sms_at: notify_incoming.py's delivery watcher re-pushes an unacked
    # call and texts the user about a call that never reached the app.)
    # how many calls actually reached the user's phone and rang, instead of finding
    # "never rings" bugs by luck. Written by notify_incoming.py (pushed/cancelled/
    # ended), the app's /call-event acks (received/shown/declined) and /accept-call.
    # No caller number is stored. Rows older than CALL_EVENTS_DAYS are purged; a
    # user's rows are deleted with their account. Report: server/call_stats.py.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS call_events (
            channel       TEXT PRIMARY KEY,
            phone_number  TEXT,
            called_did    TEXT,
            pushed_at     REAL NOT NULL,
            push_status   TEXT,
            received_at   REAL,
            shown_at      REAL,
            declined_at   REAL,
            busy_at       REAL,
            accepted_at   REAL,
            accept_result TEXT,
            cancelled_at  REAL,
            ended_at      REAL,
            resends       INTEGER,
            sms_at        REAL
        )
    """)
    # 2026-12-20 one-way-audio diagnosis: the app's "audio" call-event a few seconds
    # into the call (mic silenced by Android? permission? upload kbit/s) + app build.
    _ccols = [r[1] for r in conn.execute("PRAGMA table_info(call_events)").fetchall()]
    # 2026-12-29: "quality" call-event at hangup (packets lost/late, jitter, 1-s
    # receive/send gaps), after a call with ~1 s gaps in both directions.
    for _col in ("audio_diag", "app_build", "call_quality"):
        if _col not in _ccols:
            conn.execute(f"ALTER TABLE call_events ADD COLUMN {_col} TEXT")
    # Why people delete their account (optional, chosen in the app's delete dialog).
    # Deliberately NOT linked to the phone number: only the reason code, an optional
    # short note, and how long the account existed.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS deletion_feedback (
            id          INTEGER PRIMARY KEY AUTOINCREMENT,
            reason      TEXT NOT NULL,
            note        TEXT,
            days_active REAL,
            created_at  REAL NOT NULL
        )
    """)
    # Where the answer came from: 'app' = the in-app delete dialog (NULL on rows
    # from before the column existed). Leaving reasons from the uninstall SMS go to
    # the website contact form instead (leave_survey.py), not this table.
    _fcols = [r[1] for r in conn.execute("PRAGMA table_info(deletion_feedback)").fetchall()]
    if "source" not in _fcols:
        conn.execute("ALTER TABLE deletion_feedback ADD COLUMN source TEXT")
    leave_survey.ensure_table(conn)
    # Numbers whose account was deleted, kept DELETED_NUMBER_DAYS (2026-12-07).
    # If the app's ##21# didn't take, the carrier keeps forwarding their calls to us
    # after the account is gone; notify_incoming.py then texts them once how to stop
    # it. Phone + their old DID only — nothing else about the account survives.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS deleted_numbers (
            phone_number TEXT PRIMARY KEY,
            did_number   TEXT,
            deleted_at   REAL NOT NULL,
            sms_at       REAL
        )
    """)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS did_pool (
            did_number  TEXT PRIMARY KEY,
            assigned_to TEXT
        )
    """)
    _pcols = [r[1] for r in conn.execute("PRAGMA table_info(did_pool)").fetchall()]
    # Last time a forwarded call arrived on this DID (set by notify_incoming.py).
    # A free DID is only re-assigned after DID_QUARANTINE_DAYS of silence, so a
    # former owner's stale forwarding can't ring a new owner's phone.
    if "last_call_at" not in _pcols:
        conn.execute("ALTER TABLE did_pool ADD COLUMN last_call_at REAL")
    if "released_at" not in _pcols:
        conn.execute("ALTER TABLE did_pool ADD COLUMN released_at REAL")
    org_store.ensure_tables(conn)
    conn.commit()
    conn.close()
    log.info("DB initialised at %s", DB_PATH)


def get_user_by_phone(phone: str) -> dict | None:
    phone = _normalize_phone(phone)
    conn = db_connect()
    row = conn.execute(
        "SELECT phone_number, fcm_token, sip_extension, sip_password "
        "FROM users WHERE phone_number=?", (phone,)
    ).fetchone()
    conn.close()
    if not row:
        return None
    return {
        "phone_number":  row[0],
        "fcm_token":     row[1],
        "sip_extension": row[2],
        "sip_password":  row[3],
    }


TRIAL_DAYS = 30  # app-managed free trial length (no card required until it ends)


def _trial_info(created_at) -> dict:
    """Trial fields derived from users.created_at (UTC 'YYYY-MM-DD HH:MM:SS').
    created_at is set ONCE at first registration and never reset, so reinstalling
    the app cannot grant a fresh trial. None => brand-new user (full trial now)."""
    from datetime import datetime, timezone
    now = datetime.now(timezone.utc)
    dt = now
    if created_at:
        try:
            dt = datetime.strptime(created_at, "%Y-%m-%d %H:%M:%S").replace(tzinfo=timezone.utc)
        except Exception:
            dt = now
    elapsed_days = (now - dt).total_seconds() / 86400.0
    return {
        "trial_start_epoch": int(dt.timestamp()),
        "trial_days_left":   max(0, TRIAL_DAYS - int(elapsed_days)),
        "trial_active":      elapsed_days < TRIAL_DAYS,
    }


def _assign_dedicated_did(conn, phone: str) -> str | None:
    """Claim a free dedicated DID from the pool for this phone and record it on the
    user row. Returns the DID (digits, no '+') or None if the pool is empty."""
    quiet_since = time.time() - DID_QUARANTINE_DAYS * 86400
    # Never-called DIDs first, then the longest-silent released ones.
    row = conn.execute(
        "SELECT did_number FROM did_pool WHERE assigned_to IS NULL "
        "AND (last_call_at IS NULL OR last_call_at < ?) "
        "ORDER BY last_call_at IS NOT NULL, last_call_at, did_number LIMIT 1",
        (quiet_since,)
    ).fetchone()
    if not row:
        log.warning("DID pool exhausted — %s stays on the shared DID", phone)
        return None
    did = row[0]
    old = conn.execute("SELECT did_number FROM users WHERE phone_number=?", (phone,)).fetchone()
    old_did = old[0] if old else None
    # NB: (phone, did) — the params were once swapped, so the pool row never got
    # marked and every user was handed the same "dedicated" DID (2026-11-21).
    conn.execute("UPDATE did_pool SET assigned_to=?, released_at=NULL WHERE did_number=?", (phone, did))
    conn.execute("UPDATE users SET did_number=?, prev_did=? WHERE phone_number=?",
                 (did, old_did if old_did and old_did != did else None, phone))
    log.info("Assigned dedicated DID %s to %s (prev=%s)", did, phone, old_did)
    return did


def _diversion_safe(conn, phone: str) -> bool:
    """_carrier_sends_diversion with the result cached on the user row, so the daily
    app re-register doesn't pay for a Twilio lookup every time. Lookup failures are
    not cached (treated unsafe this time, retried next time)."""
    row = conn.execute("SELECT carrier_safe FROM users WHERE phone_number=?", (phone,)).fetchone()
    if row and row[0] is not None:
        return bool(row[0])
    safe, ok = _carrier_lookup(phone)
    if ok:
        conn.execute("UPDATE users SET carrier_safe=? WHERE phone_number=?", (int(safe), phone))
    return safe


def _ack_did(conn, phone: str, did: str):
    """Record the DID being returned to the app (see users.did_acked)."""
    conn.execute("UPDATE users SET did_acked=? WHERE phone_number=?",
                 (re.sub(r"[^0-9]", "", did or ""), phone))


def _did_owned_by_other(conn, did: str, phone: str) -> bool:
    """True if `did` is on this user's row but the pool says it belongs to someone
    else (or nobody). Left over from the swapped-params bug, which gave many users
    the same DID; such users must move to a DID of their own."""
    row = conn.execute("SELECT assigned_to FROM did_pool WHERE did_number=?", (did,)).fetchone()
    return row is not None and row[0] != phone


# Carriers CONFIRMED (from real forwarded-call traffic, 2026-11-10) to include the SIP
# Diversion header, so shared-DID routing is safe for them. Matched as lowercase
# substrings of Twilio Lookup's carrier_name. Everything NOT here (Partner/Orange,
# Cellcom, Pelephone, unknown, or a failed lookup) is treated as unsafe → dedicated DID.
# Add a carrier here only after verifying it sends Diversion.
DIVERSION_SAFE_CARRIERS = ("hot", "019", "telzar")

# A released DID must see no forwarded calls for this long before it goes to a new
# owner — otherwise a former owner's still-active *21* would ring the new owner.
DID_QUARANTINE_DAYS = 30


def _carrier_lookup(phone: str) -> tuple[bool, bool]:
    """(safe, lookup_ok). safe is True iff the number's carrier is a CONFIRMED
    Diversion-header sender (shared-DID routing is safe). False for known/suspected
    strippers, unknown carriers, or on ANY lookup failure — so the safe default is to
    give the user a dedicated DID."""
    try:
        from twilio.rest import Client
        e164 = phone if phone.startswith("+") else "+" + phone
        r = Client(TWILIO_SID, TWILIO_TOKEN).lookups.v2.phone_numbers(e164).fetch(
            fields="line_type_intelligence")
        name = ((r.line_type_intelligence or {}).get("carrier_name") or "").lower()
        safe = any(k in name for k in DIVERSION_SAFE_CARRIERS)
        log.info("Carrier lookup %s -> %r (diversion_safe=%s)", phone, name, safe)
        return safe, True
    except Exception as e:
        log.warning("Carrier lookup failed for %s (%s) -> treating as NOT diversion-safe", phone, e)
        return False, False


USER_LANGUAGES = ("he", "ru", "ar", "en")


def set_user_language(phone: str, language) -> None:
    """Store the app language sent by the app (ignored unless one of USER_LANGUAGES)."""
    lang = (language or "").strip().lower()
    if lang == "iw":
        lang = "he"
    if lang not in USER_LANGUAGES:
        return
    try:
        conn = db_connect()
        try:
            conn.execute("UPDATE users SET language=? WHERE phone_number=? AND "
                         "COALESCE(language,'')<>?", (lang, _normalize_phone(phone), lang))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("set_user_language failed: %s", e)


def register_user(phone: str, fcm_token: str, srtp: bool = False) -> dict:
    """Create user or update their FCM token. Returns SIP credentials + trial status.

    DID assignment: a user keeps any dedicated DID already on their row; otherwise we
    try to claim one from did_pool (migrating existing users as DIDs become available);
    if the pool is empty they stay on the shared DID_NUMBER (did_number NULL) and
    routing falls back to the Diversion header."""
    # Store the canonical (normalized) phone so /delete, /register-token and the
    # incoming-call lookups all match. _normalize_phone strips the leading "+"
    # (PJSIP dials digits only); it is idempotent, so re-registration matches the
    # stored row and reuses the same extension instead of allocating a new one.
    phone = _normalize_phone(phone)
    conn = db_connect()
    existing = conn.execute(
        "SELECT sip_extension, sip_password, created_at, did_number FROM users WHERE phone_number=?",
        (phone,)
    ).fetchone()

    if existing:
        conn.execute(
            "UPDATE users SET fcm_token=?, uninstalled_at=NULL, token_dead_at=NULL WHERE phone_number=?",
            (fcm_token, phone)
        )
        # Admin-granted fresh trial (one time): restart the trial clock now.
        if conn.execute("SELECT 1 FROM trial_grants WHERE phone_number=? AND used_at IS NULL",
                        (phone,)).fetchone():
            conn.execute("UPDATE users SET created_at=CURRENT_TIMESTAMP WHERE phone_number=?", (phone,))
            conn.execute("UPDATE trial_grants SET used_at=? WHERE phone_number=?", (time.time(), phone))
            existing = conn.execute(
                "SELECT sip_extension, sip_password, created_at, did_number FROM users WHERE phone_number=?",
                (phone,)
            ).fetchone()
            log.info("Granted trial used by %s: trial restarts now", _safe_callerid(phone))
        # Keep an existing dedicated DID. Otherwise, only assign one if the carrier is
        # NOT a confirmed Diversion sender (Diversion-safe carriers stay on shared DID).
        did = existing[3]
        if did and _is_il_mobile(phone) and _did_owned_by_other(conn, did, phone):
            # Shares a DID with other users (swapped-params bug). Move to a free one;
            # if the pool is empty, keep the shared DID for now — clearing it would
            # not change where the handset forwards, only break routing further.
            new_did = _assign_dedicated_did(conn, phone)
            if new_did:
                log.info("Moved %s off shared DID %s -> %s", phone, did, new_did)
                did = new_did
        if not did and _is_il_mobile(phone) and not _diversion_safe(conn, phone):
            did = _assign_dedicated_did(conn, phone)
        _ack_did(conn, phone, did or _shared_did_for(phone))
        conn.commit()
        conn.close()
        log.info("Updated FCM token for existing user %s (did=%s)", phone, did or "shared")
        if srtp:
            set_endpoint_srtp_strict(existing[0])
        return {
            "sip_extension": existing[0],
            "sip_password":  existing[1],
            "did_number":    did or _shared_did_for(phone),
            **_trial_info(existing[2]),
        }

    # New user: assign next extension number. "vocaguard_" is 10 chars, so the
    # numeric suffix starts at position 11 (SQLite SUBSTR is 1-indexed). The old
    # code used position 12, which dropped the first digit of every extension and
    # produced tiny, colliding numbers — e.g. vocaguard_1001/1002 parsed as 1/2,
    # so the "next" extension was vocaguard_3, which already existed → UNIQUE
    # constraint failure on register. max(..., 1000)+1 keeps allocation monotonic
    # and always above both the true max and any stray small-numbered rows.
    row = conn.execute(
        "SELECT MAX(CAST(SUBSTR(sip_extension, 11) AS INTEGER)) FROM users "
        "WHERE sip_extension LIKE 'vocaguard_%'"
    ).fetchone()
    next_num  = max(row[0] or 0, 1000) + 1
    sip_ext   = f"vocaguard_{next_num}"
    sip_pass  = secrets.token_urlsafe(16)

    # A number that had an account before keeps its original trial start.
    prior_trial = _prior_trial_start(conn, phone)
    # Back with a new account: forwarding to us is wanted again.
    conn.execute("DELETE FROM deleted_numbers WHERE phone_number=?", (phone,))
    conn.execute(
        "INSERT INTO users (phone_number, fcm_token, sip_extension, sip_password, created_at) "
        "VALUES (?, ?, ?, ?, COALESCE(?, CURRENT_TIMESTAMP))",
        (phone, fcm_token, sip_ext, sip_pass, prior_trial)
    )
    if prior_trial:
        log.info("New account for %s continues trial started %s", _safe_callerid(phone), prior_trial)
    # Carrier-aware DID: Diversion-safe carriers (HOT/019) use the shared DID; everyone
    # else (Partner/Cellcom/Pelephone/unknown) gets a dedicated DID when the pool has one.
    # Non-Israeli-mobile numbers (typos, foreign, Play pre-launch robots) stay shared.
    if not _is_il_mobile(phone) or _diversion_safe(conn, phone):
        did = None
    else:
        did = _assign_dedicated_did(conn, phone)
    _ack_did(conn, phone, did or _shared_did_for(phone))
    conn.commit()
    conn.close()

    provision_pjsip_user(sip_ext, sip_pass)
    if srtp:
        set_endpoint_srtp_strict(sip_ext)
    log.info("Registered new user %s → extension %s (did=%s)", phone, sip_ext, did or "shared")

    return {
        "sip_extension": sip_ext,
        "sip_password":  sip_pass,
        "did_number":    did or _shared_did_for(phone),
        **_trial_info(prior_trial),   # None → brand-new number, full trial from now
    }


# ---------------------------------------------------------------------------
# Per-user auth (security audit 2026-11-23, findings 1/3/5)
#
# The shared TOKEN_SERVER_SECRET ships in every APK, so it proves nothing. A user
# now gets a random per-device auth token from /register, but only after proving
# the number is theirs:
#   * "cli" ticket: the onboarding verification call. verify_number.py sees the
#     caller ID and pushes a ticket (HMAC over phone + fcm_token) to the app.
#   * "sms" ticket: a 6-digit code texted to the number (/verify-number/sms).
# Caller ID can be spoofed, so taking over an EXISTING account needs an sms ticket
# (or the same FCM token the account already has: same device).
# Every other endpoint then requires the token for accounts that have one. Accounts
# without one (app builds <= 1.0.26) keep working while legacy access is allowed;
# `touch /opt/vocaguard/legacy_auth_off` turns that off once old builds are gone.
# ---------------------------------------------------------------------------
import hashlib, hmac

AUTH_KEY_FILE   = "/opt/vocaguard/verify_hmac.key"   # root:asterisk 0640, shared with verify_number.py
LEGACY_OFF_FILE = "/opt/vocaguard/legacy_auth_off"
TICKET_TTL      = 900      # seconds a verification ticket stays valid
SMS_CODE_TTL    = 600      # seconds an SMS code stays valid
SMS_MAX_TRIES   = 5        # wrong guesses before the code is burned
CHANNEL_TTL     = 600      # seconds after the push that a call can be accepted/hung up
REPORT_CHANNEL_TTL = 6 * 3600  # audio/quality reports arrive at hangup, calls can be long

_auth_key_cache: bytes | None = None


def _auth_key() -> bytes:
    global _auth_key_cache
    if _auth_key_cache is None:
        with open(AUTH_KEY_FILE) as f:
            _auth_key_cache = f.read().strip().encode()
    return _auth_key_cache


def legacy_allowed() -> bool:
    return not os.path.exists(LEGACY_OFF_FILE)


def _ticket_sig(method: str, exp: int, phone: str, fcm: str) -> str:
    msg = f"{method}|{exp}|{phone}|{fcm}".encode()
    return hmac.new(_auth_key(), msg, hashlib.sha256).hexdigest()


def make_ticket(phone: str, fcm: str, method: str) -> str:
    """'<method>.<expiry>.<hmac>' proving `phone` was verified for this fcm_token.
    verify_number.py builds the same format (keep the two in sync)."""
    exp = int(time.time()) + TICKET_TTL
    return f"{method}.{exp}.{_ticket_sig(method, exp, _normalize_phone(phone), fcm)}"


def check_ticket(ticket: str, phone: str, fcm: str) -> str | None:
    """The ticket's method ('cli' / 'sms') if valid for this phone + fcm_token."""
    try:
        method, exp_s, sig = (ticket or "").split(".")
        exp = int(exp_s)
    except ValueError:
        return None
    if method not in ("cli", "sms") or exp < time.time():
        return None
    good = _ticket_sig(method, exp, _normalize_phone(phone), fcm)
    return method if hmac.compare_digest(good, sig) else None


def _hash_token(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


def issue_auth_token(phone: str) -> str:
    """New per-device token for this user (replaces any previous one)."""
    token = secrets.token_urlsafe(32)
    conn = db_connect()
    try:
        conn.execute("UPDATE users SET auth_hash=? WHERE phone_number=?",
                     (_hash_token(token), _normalize_phone(phone)))
        conn.commit()
    finally:
        conn.close()
    return token


def auth_token_valid(phone: str, token: str) -> bool:
    if not phone or not token:
        return False
    conn = db_connect()
    try:
        row = conn.execute("SELECT auth_hash FROM users WHERE phone_number=?",
                           (_normalize_phone(phone),)).fetchone()
    finally:
        conn.close()
    return bool(row and row[0]) and hmac.compare_digest(row[0], _hash_token(token))


_LAST_SEEN_EVERY = 600.0   # seconds; write at most once per user per 10 min
_last_seen_written: dict[str, float] = {}   # phone -> time.monotonic() of last write
_last_seen_lock = threading.Lock()


def touch_last_seen(phone: str) -> None:
    """Record activity for DAU/WAU stats. Throttled in memory so busy users don't
    turn every request into a DB write; never raises (stats must not break a request)."""
    phone = _normalize_phone(phone)
    if not phone:
        return
    now = time.monotonic()
    with _last_seen_lock:
        if now - _last_seen_written.get(phone, -_LAST_SEEN_EVERY) < _LAST_SEEN_EVERY:
            return
        _last_seen_written[phone] = now
    try:
        conn = db_connect()
        try:
            conn.execute("UPDATE users SET last_seen=? WHERE phone_number=?", (time.time(), phone))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("last_seen update failed: %s", e)


def user_has_auth(phone: str) -> bool:
    conn = db_connect()
    try:
        row = conn.execute("SELECT auth_hash FROM users WHERE phone_number=?",
                           (_normalize_phone(phone),)).fetchone()
    finally:
        conn.close()
    return bool(row and row[0])


def channel_belongs_to(channel: str, phone: str, ttl: float = CHANNEL_TTL) -> bool:
    """True if notify_incoming.py pushed this call to this user within `ttl` seconds."""
    phone = _normalize_phone(phone)
    conn = db_connect()
    try:
        row = conn.execute(
            "SELECT c.phone_number, c.fcm_token, u.fcm_token FROM call_channels c "
            "LEFT JOIN users u ON u.phone_number = ? WHERE c.channel = ? AND c.created_at > ?",
            (phone, channel, time.time() - ttl)).fetchone()
    finally:
        conn.close()
    if not row:
        return False
    pushed_phone, pushed_fcm, user_fcm = row
    return pushed_phone == phone or (bool(pushed_fcm) and pushed_fcm == user_fcm)


# App acks for call-delivery tracking → call_events column they stamp.
CALL_EVENT_COLUMNS = {
    "received": "received_at",   # incoming_call push reached the app
    "shown":    "shown_at",      # ring screen actually came up
    "declined": "declined_at",   # user tapped Decline
    "busy":     "busy_at",       # app dropped the push: another call in progress
}


def record_call_event(channel: str, column: str, accept_result: str | None = None) -> None:
    """Stamp one call_events column (first time only). Best-effort: tracking must
    never break call handling."""
    if column not in set(CALL_EVENT_COLUMNS.values()) | {"accepted_at"}:
        return
    try:
        conn = db_connect()
        try:
            conn.execute(f"UPDATE call_events SET {column}=COALESCE({column}, ?) WHERE channel=?",
                         (time.time(), channel))
            if accept_result:
                conn.execute("UPDATE call_events SET accept_result=? WHERE channel=?",
                             (accept_result, channel))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("call_events %s write failed: %s", column, e)


def record_call_diag_build(channel: str, app_build: str) -> None:
    try:
        conn = db_connect()
        try:
            conn.execute("UPDATE call_events SET app_build=COALESCE(app_build, ?) WHERE channel=?",
                         (app_build, channel))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("call_events app_build write failed: %s", e)


def record_call_quality(channel: str, quality: str, app_build: str) -> None:
    """Store the app's end-of-call network quality summary (best-effort)."""
    try:
        conn = db_connect()
        try:
            conn.execute("UPDATE call_events SET call_quality=?, app_build=COALESCE(app_build, ?) "
                         "WHERE channel=?", (quality, app_build or None, channel))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("call_events call_quality write failed: %s", e)


def record_call_diag(channel: str, diag: str, app_build: str) -> None:
    """Store the app's in-call audio snapshot (best-effort, like the acks)."""
    try:
        conn = db_connect()
        try:
            conn.execute("UPDATE call_events SET audio_diag=?, app_build=COALESCE(app_build, ?) "
                         "WHERE channel=?", (diag, app_build or None, channel))
            conn.commit()
        finally:
            conn.close()
    except Exception as e:
        log.warning("call_events audio_diag write failed: %s", e)


DELETION_REASONS = {"no_ring", "audio", "no_scams", "price", "privacy", "battery",
                    "switching", "other"}


def record_deletion_feedback(phone: str, reason: str, note: str, source: str = "app") -> bool:
    """Store why an account was deleted — reason + note + account age only, never
    the phone number (the row can't be tied back to the user)."""
    reason = (reason or "").strip().lower()
    if reason not in DELETION_REASONS:
        return False
    note = re.sub(r"\s+", " ", (note or "")).strip()[:300] or None
    try:
        conn = db_connect()
        try:
            # created_at is UTC "YYYY-MM-DD HH:MM:SS" (trial start, kept across re-signups).
            row = conn.execute("SELECT ROUND(julianday('now') - julianday(created_at), 1) "
                               "FROM users WHERE phone_number=?", (phone,)).fetchone()
            days = row[0] if row else None
            conn.execute("INSERT INTO deletion_feedback (reason, note, days_active, created_at, source) "
                         "VALUES (?, ?, ?, ?, ?)", (reason, note, days, time.time(), source))
            conn.commit()
        finally:
            conn.close()
        log.info("Deletion feedback (%s): reason=%s days_active=%s note=%s",
                 source, reason, days, bool(note))
        return True
    except Exception as e:
        log.warning("deletion_feedback write failed: %s", e)
        return False


# SMS codes cost money and SMS-pumping fraud targets exactly this kind of endpoint,
# so: only Israeli mobiles and US/Canada numbers, and tight per-number / per-IP /
# global caps (in memory; reset on restart, which is fine at this volume).
_SMS_PER_PHONE_HOUR = 3
_SMS_PER_PHONE_DAY  = 6
_SMS_PER_IP_HOUR    = 10
_SMS_GLOBAL_DAY     = 200
_sms_log: list[tuple[float, str, str]] = []   # (time, phone, ip)
_sms_lock = threading.Lock()


def _sms_allowed(phone: str, ip: str) -> bool:
    now = time.time()
    with _sms_lock:
        _sms_log[:] = [e for e in _sms_log if now - e[0] < 86400]
        if len(_sms_log) >= _SMS_GLOBAL_DAY:
            return False
        if sum(1 for t, p, _ in _sms_log if p == phone) >= _SMS_PER_PHONE_DAY:
            return False
        if sum(1 for t, p, _ in _sms_log if p == phone and now - t < 3600) >= _SMS_PER_PHONE_HOUR:
            return False
        if sum(1 for t, _, i in _sms_log if i == ip and now - t < 3600) >= _SMS_PER_IP_HOUR:
            return False
        _sms_log.append((now, phone, ip))
        return True


# ---------------------------------------------------------------------------
# Link checking (/check-link): is a link in a message a known scam site?
# ---------------------------------------------------------------------------
# Google Web Risk Lookup API (uris.search) only. NEVER call threatLists.computeDiff
# (the Update API): once used, Google bills every lookup at the hashes.search rate,
# 100x the Lookup price. No key file → verdict "unknown" (the app's own checks
# still run). Privacy: the full link is sent to Google but never logged here; logs
# carry the host only, since links can hold personal tokens.
WEBRISK_KEY_FILE   = "/opt/vocaguard/webrisk_key.txt"
LINK_CACHE_TTL     = 86400       # one Web Risk call per link per day, across all users
LINK_MAX_PER_REQ   = 5
_LINK_PER_PHONE_HOUR = 60
# Web Risk calls per day across everyone (cache hits are free). 3000/day ≈ 90k/month,
# inside the free 100k; past it the verdict is "unknown". Raise it deliberately when
# the user base needs it (paid tier: $0.50 per 1,000).
_WEBRISK_PER_DAY   = 3000
_link_cache: dict[str, tuple[float, dict]] = {}
_link_log: list[tuple[float, str]] = []
_webrisk_log: list[float] = []
_link_lock = threading.Lock()


def _webrisk_key() -> str:
    try:
        with open(WEBRISK_KEY_FILE) as f:
            return f.read().strip()
    except OSError:
        return ""


def _link_allowed(who: str) -> bool:
    now = time.time()
    with _link_lock:
        _link_log[:] = [e for e in _link_log if now - e[0] < 3600]
        if sum(1 for _, w in _link_log if w == who) >= _LINK_PER_PHONE_HOUR:
            return False
        _link_log.append((now, who))
        return True


def _link_cache_key(url: str) -> str:
    """The link without query string / fragment: same page, same verdict."""
    return re.split(r"[?#]", url, maxsplit=1)[0].lower()


# ── Phase 2: short-link expansion, domain age, community reports ──────────────

# Only these services are ever contacted to expand a link. The server reads their
# redirect (Location header) and never opens the destination itself, so a message
# can't make the server fetch arbitrary or internal addresses.
SHORTENER_HOSTS = {
    "bit.ly", "tinyurl.com", "t.co", "cutt.ly", "rb.gy", "is.gd", "s.id", "tiny.cc",
    "shorturl.at", "ow.ly", "t.ly", "did.li", "rebrand.ly", "short.gy", "v.gd",
    "lnkd.in", "qrco.de", "tiny.one",
}
# Never listed by community reports, whatever users report (mirrors the app's list).
OFFICIAL_DOMAINS = (
    "gov.il", "israelpost.co.il", "bankhapoalim.co.il", "leumi.co.il", "bankleumi.co.il",
    "leumicard.co.il", "discountbank.co.il", "mizrahi-tefahot.co.il", "fibi.co.il",
    "isracard.co.il", "max.co.il", "cal-online.co.il", "clalit.co.il", "maccabi4u.co.il",
    "meuhedet.co.il", "leumit.co.il", "whatsapp.com", "wa.me", "youtube.com", "youtu.be",
    "waze.com", "apple.com", "paypal.com", "microsoft.com",
)
# Two-label public suffixes, so "shop.example.co.il" → registrable "example.co.il".
_TWO_LABEL_SUFFIXES = {
    "co.il", "org.il", "net.il", "ac.il", "gov.il", "muni.il", "k12.il",
    "co.uk", "org.uk", "com.au", "com.br", "co.za", "com.tr", "com.cn", "co.in",
}
LINK_REPORTS_NEEDED = 3            # different users before a domain counts as dangerous
LINK_REPORT_WINDOW  = 60 * 86400   # reports older than this don't count
DOMAIN_AGE_TTL      = 7 * 86400
_RDAP_PER_DAY       = 2000
_domain_age_cache: dict[str, tuple[float, int | None]] = {}
_rdap_log: list[float] = []


def registrable_domain(host: str) -> str:
    labels = host.lower().strip(".").split(".")
    if len(labels) >= 3 and ".".join(labels[-2:]) in _TWO_LABEL_SUFFIXES:
        return ".".join(labels[-3:])
    return ".".join(labels[-2:])


def _is_official(host: str) -> bool:
    return any(host == d or host.endswith("." + d) for d in OFFICIAL_DOMAINS)


import urllib.request as _urlreq
import urllib.error as _urlerr

_expand_cache: dict[str, tuple[float, str | None]] = {}


class _NoRedirect(_urlreq.HTTPRedirectHandler):
    def redirect_request(self, *a, **kw):
        return None                 # surface the 3xx so we read Location ourselves


def expand_short_link(url: str) -> str | None:
    """Where a short link leads, by reading redirects from shortener services only
    (at most 4 hops). None if it isn't a short link or can't be expanded."""
    from urllib.parse import urlsplit
    host = (urlsplit(url).hostname or "").lower()
    if host.removeprefix("www.") not in SHORTENER_HOSTS:
        return None
    now = time.time()
    with _link_lock:
        hit = _expand_cache.get(url)
        if hit and now - hit[0] < LINK_CACHE_TTL:
            return hit[1]
    expanded = _follow_shortener(url)
    with _link_lock:
        if len(_expand_cache) > 20000:
            _expand_cache.clear()
        _expand_cache[url] = (now, expanded)
    return expanded


def _follow_shortener(url: str) -> str | None:
    from urllib.parse import urlsplit, urljoin
    opener = _urlreq.build_opener(_NoRedirect)
    current, expanded = url, None
    for _ in range(4):
        host = (urlsplit(current).hostname or "").lower()
        if host.startswith("www."):
            host = host[4:]
        if host not in SHORTENER_HOSTS:
            break
        # GET (some shorteners refuse HEAD); the body isn't read, only the redirect.
        req = _urlreq.Request(current, headers={"User-Agent": "Mozilla/5.0 (link check)"})
        try:
            with opener.open(req, timeout=4) as r:
                loc = r.headers.get("Location")
        except _urlerr.HTTPError as e:
            loc = e.headers.get("Location") if 300 <= e.code < 400 else None
        except Exception:
            loc = None
        if not loc:
            break
        current = expanded = urljoin(current, loc)
    return expanded


def domain_age_days(host: str) -> int | None:
    """Days since the domain was registered (RDAP), or None if unknown. Cached a week."""
    from datetime import datetime, timezone
    dom = registrable_domain(host)
    now = time.time()
    with _link_lock:
        hit = _domain_age_cache.get(dom)
        if hit and now - hit[0] < DOMAIN_AGE_TTL:
            return hit[1]
        _rdap_log[:] = [t for t in _rdap_log if now - t < 86400]
        if len(_rdap_log) >= _RDAP_PER_DAY:
            return None
        _rdap_log.append(now)
    age = None
    try:
        req = _urlreq.Request("https://rdap.org/domain/" + dom,
                              headers={"Accept": "application/rdap+json"})
        with _urlreq.urlopen(req, timeout=5) as r:
            data = json.loads(r.read().decode() or "{}")
        for ev in data.get("events") or []:
            if ev.get("eventAction") == "registration" and ev.get("eventDate"):
                reg = datetime.fromisoformat(ev["eventDate"].replace("Z", "+00:00"))
                age = max(0, (datetime.now(timezone.utc) - reg).days)
                break
    except Exception as e:
        log.info("check-link: no RDAP age for %s (%s)", dom, type(e).__name__)
    with _link_lock:
        _domain_age_cache[dom] = (now, age)
    return age


def community_link_reports(host: str) -> int:
    """Different users who reported this domain as a scam within the window."""
    dom = registrable_domain(host)
    conn = db_connect()
    try:
        conn.execute("DELETE FROM community_links WHERE created_at < ?",
                     (time.time() - LINK_REPORT_WINDOW,))
        conn.commit()
        return conn.execute(
            "SELECT COUNT(*) FROM community_links WHERE domain=? AND created_at>?",
            (dom, time.time() - LINK_REPORT_WINDOW)).fetchone()[0]
    finally:
        conn.close()


def report_link(url: str, reporter_phone: str) -> bool:
    """Record one user's scam report for the link's domain. False if not reportable."""
    from urllib.parse import urlsplit
    if not re.match(r"(?i)^https?://", url):
        url = "http://" + url
    host = (urlsplit(url).hostname or "").lower()
    if not host or "." not in host or _is_official(host) or host in SHORTENER_HOSTS:
        return False
    reporter = hmac.new(_auth_key(), b"linkreport|" + _normalize_phone(reporter_phone).encode(),
                        hashlib.sha256).hexdigest()
    conn = db_connect()
    try:
        # Reports expire after LINK_REPORT_WINDOW (privacy policy §5): delete, don't
        # just ignore, the old ones.
        conn.execute("DELETE FROM community_links WHERE created_at < ?",
                     (time.time() - LINK_REPORT_WINDOW,))
        conn.execute("INSERT OR IGNORE INTO community_links (domain, reporter, created_at) "
                     "VALUES (?, ?, ?)", (registrable_domain(host), reporter, time.time()))
        conn.commit()
    finally:
        conn.close()
    log.info("report-link: domain=%s", registrable_domain(host))
    return True


def check_link(url: str) -> dict:
    """check_link_basic + phase 2: follows short links, adds the domain's age and
    community reports. Extra keys: expanded_to, domain_age_days."""
    from urllib.parse import urlsplit
    original = url.strip()
    if not re.match(r"(?i)^https?://", original):
        original = "http://" + original
    expanded = expand_short_link(original)
    target = expanded or original
    host = (urlsplit(target).hostname or "").lower()
    result = check_link_basic(target)
    result["url"] = original
    if expanded:
        result["expanded_to"] = expanded
    if not host or _is_official(host):
        return result
    reports = community_link_reports(host)
    if result.get("verdict") != "dangerous" and reports >= LINK_REPORTS_NEEDED:
        result["verdict"] = "dangerous"
        result["reason"] = f"reported as a scam by {reports} VocaGuard users"
    age = domain_age_days(host)
    if age is not None:
        result["domain_age_days"] = age
    return result


def check_link_basic(url: str) -> dict:
    """{"url", "verdict": dangerous|not_listed|unknown, "reason"} for one link.
    unknown = couldn't check (no key, error, bad input)."""
    from urllib.parse import urlsplit, urlencode
    import urllib.request
    url = url.strip()
    if not re.match(r"(?i)^https?://", url):
        url = "http://" + url
    host = (urlsplit(url).hostname or "").lower()
    if not host or len(url) > 2048:
        return {"url": url, "verdict": "unknown", "reason": ""}
    ck = _link_cache_key(url)
    now = time.time()
    with _link_lock:
        hit = _link_cache.get(ck)
        if hit and now - hit[0] < LINK_CACHE_TTL:
            return {"url": url, **hit[1]}
    key = _webrisk_key()
    if not key:
        return {"url": url, "verdict": "unknown", "reason": ""}
    with _link_lock:
        _webrisk_log[:] = [t for t in _webrisk_log if now - t < 86400]
        if len(_webrisk_log) >= _WEBRISK_PER_DAY:
            log.warning("check-link: daily Web Risk budget (%d) used up", _WEBRISK_PER_DAY)
            return {"url": url, "verdict": "unknown", "reason": ""}
        _webrisk_log.append(now)
    result = {"verdict": "unknown", "reason": ""}
    try:
        q = urlencode([("threatTypes", "SOCIAL_ENGINEERING"), ("threatTypes", "MALWARE"),
                       ("threatTypes", "UNWANTED_SOFTWARE"), ("uri", url), ("key", key)])
        with urllib.request.urlopen(
                "https://webrisk.googleapis.com/v1/uris:search?" + q, timeout=5) as r:
            body = json.loads(r.read().decode() or "{}")
        threats = (body.get("threat") or {}).get("threatTypes") or []
        if threats:
            kind = "phishing" if "SOCIAL_ENGINEERING" in threats else "malware"
            result = {"verdict": "dangerous", "reason": f"Google lists this site as {kind}"}
            log.warning("check-link: DANGEROUS host=%s threats=%s", host, threats)
        else:
            # Not on Google's list. That is not proof of safety (new scam sites
            # aren't listed yet), so the app still applies its own checks.
            result = {"verdict": "not_listed", "reason": ""}
    except Exception as e:
        # Don't cache failures: the next message retries.
        log.warning("check-link: Web Risk error for host=%s: %s", host, e)
        return {"url": url, "verdict": "unknown", "reason": ""}
    with _link_lock:
        if len(_link_cache) > 20000:          # crude bound; entries expire anyway
            _link_cache.clear()
        _link_cache[ck] = (now, result)
    return {"url": url, **result}


def sms_destination_ok(phone: str) -> bool:
    return _is_il_mobile(phone) or bool(_NANP_RE.match(phone))


def send_sms_code(phone: str, fcm: str) -> None:
    """Store a fresh code for this phone + fcm_token and text it."""
    phone = _normalize_phone(phone)
    code = f"{secrets.randbelow(900000) + 100000}"
    conn = db_connect()
    try:
        conn.execute("DELETE FROM sms_codes WHERE created_at < ?", (time.time() - SMS_CODE_TTL,))
        conn.execute(
            "INSERT OR REPLACE INTO sms_codes (phone_number, code_hash, fcm_token, created_at, attempts) "
            "VALUES (?, ?, ?, ?, 0)", (phone, _hash_token(code), fcm, time.time()))
        conn.commit()
    finally:
        conn.close()
    body = f"VocaGuard code: {code}\nקוד האימות שלך ב-VocaGuard: {code}"
    sms = sms_sender.send("+" + phone, body)
    log.info("verification SMS to %s sid=%s", phone, sms.sid)


def check_sms_code(phone: str, fcm: str, code: str) -> str:
    """'ok' / 'wrong' / 'expired' (also: no code pending, or too many tries)."""
    phone = _normalize_phone(phone)
    conn = db_connect()
    try:
        row = conn.execute("SELECT code_hash, fcm_token, created_at, attempts FROM sms_codes "
                           "WHERE phone_number=?", (phone,)).fetchone()
        if (not row or row[1] != fcm or time.time() - row[2] > SMS_CODE_TTL
                or row[3] >= SMS_MAX_TRIES):
            return "expired"
        if not hmac.compare_digest(row[0], _hash_token(re.sub(r"[^0-9]", "", code or ""))):
            conn.execute("UPDATE sms_codes SET attempts = attempts + 1 WHERE phone_number=?", (phone,))
            conn.commit()
            return "wrong"
        conn.execute("DELETE FROM sms_codes WHERE phone_number=?", (phone,))
        conn.commit()
        return "ok"
    finally:
        conn.close()


def register_auth_decision(phone: str, fcm: str, ticket: str, token: str, new_app: bool):
    """Who may register this number. Returns (allowed, issue_token, error)."""
    phone = _normalize_phone(phone)
    conn = db_connect()
    try:
        row = conn.execute("SELECT fcm_token, auth_hash FROM users WHERE phone_number=?",
                           (phone,)).fetchone()
    finally:
        conn.close()
    method = check_ticket(ticket, phone, fcm) if ticket else None
    if row:
        stored_fcm, auth_hash = row
        if auth_hash and token and hmac.compare_digest(auth_hash, _hash_token(token)):
            return True, False, ""          # the device that already holds the token
        if method == "sms":
            return True, True, ""           # proved they receive SMS on this number
        if stored_fcm and stored_fcm == fcm:
            # Same app install that owns the account. Only a new build gets a token:
            # an old build can't send it back, and the stored hash would then lock it
            # out of every other endpoint (_caller_ok).
            return True, new_app, ""
        # No shortcut for old builds here: "old build" is just a missing field, so it
        # let anyone claim an existing account that had no token yet (2026-12-02).
        return False, False, "sms_required"
    if method:
        return True, True, ""
    if not new_app and legacy_allowed():
        return True, False, ""
    return False, False, "verification_required"


VERIFY_TTL = 300  # seconds a number-verification nonce stays valid


def create_verify_session(fcm_token: str) -> dict:
    """Create a one-shot number-verification nonce bound to an FCM token.

    Returns {verify_number, code, ttl}. The app dials verify_number and sends
    `code` as DTMF; verify_number.py maps it back to this fcm_token and pushes
    the caller's ANI (the device's real number) to the app. Purges expired
    nonces on every call so the table can't grow unbounded."""
    conn = db_connect()
    try:
        now = time.time()
        conn.execute("DELETE FROM verify_sessions WHERE created_at < ?", (now - VERIFY_TTL,))
        code = ""
        for _ in range(10):
            candidate = f"{secrets.randbelow(900000) + 100000}"  # 6 digits, no leading zero
            if not conn.execute("SELECT 1 FROM verify_sessions WHERE code=?", (candidate,)).fetchone():
                code = candidate
                break
        if not code:
            raise RuntimeError("could not allocate a free verification code")
        conn.execute(
            "INSERT OR REPLACE INTO verify_sessions (code, fcm_token, created_at) VALUES (?, ?, ?)",
            (code, fcm_token, now)
        )
        conn.commit()
    finally:
        conn.close()
    log.info("Verify session created code=%s tail=%s", code, fcm_token[-10:])
    return {"verify_number": DID_NUMBER, "code": code, "ttl": VERIFY_TTL}


def stored_fcm_differs(phone: str, fcm_token: str) -> bool:
    """True if the user exists and has a different FCM token on file."""
    conn = db_connect()
    try:
        row = conn.execute("SELECT fcm_token FROM users WHERE phone_number=?",
                           (_normalize_phone(phone),)).fetchone()
    finally:
        conn.close()
    return bool(row and row[0] and row[0] != fcm_token)


def update_fcm_token(phone: str, fcm_token: str) -> bool:
    """Update FCM token for an existing user. Returns False if user not found."""
    phone = _normalize_phone(phone)
    conn = db_connect()
    cur = conn.execute(
        "UPDATE users SET fcm_token=?, uninstalled_at=NULL, token_dead_at=NULL WHERE phone_number=?",
        (fcm_token, phone)
    )
    conn.commit()
    updated = cur.rowcount > 0
    conn.close()
    if updated:
        log.info("FCM token refreshed for %s", phone)
    return updated


DELETED_NUMBER_DAYS = 30   # privacy policy §2: stale-forwarding safety net
TRIAL_HISTORY_DAYS = 730   # how long a deleted account's trial start is remembered


def _trial_hash(phone: str) -> str:
    """Keyed hash of the phone number: the same number always maps to the same value,
    but the table can't be turned back into phone numbers without the server key."""
    return hmac.new(_auth_key(), b"trial|" + _normalize_phone(phone).encode(),
                    hashlib.sha256).hexdigest()


def _remember_trial(conn, phone: str):
    """Before deleting an account: keep when its trial started (the earliest seen)."""
    row = conn.execute("SELECT created_at FROM users WHERE phone_number=?", (phone,)).fetchone()
    if not row or not row[0]:
        return
    h = _trial_hash(phone)
    old = conn.execute("SELECT trial_started_at FROM trial_history WHERE phone_hash=?", (h,)).fetchone()
    started = min(row[0], old[0]) if old else row[0]
    conn.execute("INSERT OR REPLACE INTO trial_history (phone_hash, trial_started_at, deleted_at) "
                 "VALUES (?, ?, ?)", (h, started, time.time()))


def _prior_trial_start(conn, phone: str) -> str | None:
    """Trial start of an earlier, deleted account on this number (None if none)."""
    conn.execute("DELETE FROM trial_history WHERE deleted_at < ?",
                 (time.time() - TRIAL_HISTORY_DAYS * 86400,))
    row = conn.execute("SELECT trial_started_at FROM trial_history WHERE phone_hash=?",
                       (_trial_hash(phone),)).fetchone()
    return row[0] if row else None


def delete_user(phone: str) -> bool:
    """Remove a user from the DB and from pjsip_users.conf, then reload PJSIP."""
    phone = _normalize_phone(phone)
    conn = db_connect()
    try:
        row = conn.execute(
            "SELECT sip_extension FROM users WHERE phone_number=?", (phone,)
        ).fetchone()
        if not row:
            return False
        ext = row[0]
        _remember_trial(conn, phone)
        # Safety net for a ##21# that didn't take: remember the number (and the DID
        # its forwarding points at) so a stale forwarded call can text them once.
        did = conn.execute("SELECT did_number FROM users WHERE phone_number=?", (phone,)).fetchone()
        conn.execute("DELETE FROM deleted_numbers WHERE deleted_at < ?",
                     (time.time() - DELETED_NUMBER_DAYS * 86400,))
        conn.execute("INSERT OR REPLACE INTO deleted_numbers (phone_number, did_number, deleted_at) "
                     "VALUES (?, ?, ?)", (phone, did[0] if did else None, time.time()))
        conn.execute("DELETE FROM users WHERE phone_number=?", (phone,))
        # Return their dedicated DID to the pool. It is only re-assigned after
        # DID_QUARANTINE_DAYS without calls (stale forwarding protection).
        conn.execute("UPDATE did_pool SET assigned_to=NULL, released_at=? WHERE assigned_to=?",
                     (time.time(), phone))
        # Their scam reports stay on the community blocklist, but no longer name
        # them (privacy policy §5). reported_by is stored as the app sent it
        # ("+972…" or digits), so compare digits only.
        conn.execute(
            "UPDATE community_blocklist SET reported_by='' "
            "WHERE replace(replace(reported_by,'+',''),' ','') = ?", (phone,))
        conn.execute("DELETE FROM call_events WHERE phone_number=?", (phone,))
        org_store.forget_user(conn, phone)
        conn.commit()
    finally:
        conn.close()

    try:
        with open(PJSIP_USERS_FILE, "r") as fh:
            lines = fh.readlines()
        skip_headers = {"[" + ext + "]", "[auth_" + ext + "]"}
        out, skip = [], False
        for line in lines:
            stripped = line.strip()
            if stripped.startswith("[") and stripped.endswith("]"):
                skip = stripped in skip_headers
            if not skip:
                out.append(line)
        with open(PJSIP_USERS_FILE, "w") as fh:
            fh.writelines(out)
    except Exception as e:
        log.error("delete_user: pjsip cleanup failed for %s: %s", ext, e)

    result = subprocess.run(
        ["asterisk", "-rx", "module reload res_pjsip.so"],
        capture_output=True, text=True, timeout=10
    )
    log.info("PJSIP reload after delete %s: %s", ext, (result.stdout + result.stderr).strip())
    log.info("User deleted: phone=%s ext=%s", phone, ext)
    return True


# ---------------------------------------------------------------------------
# Dynamic PJSIP provisioning
# ---------------------------------------------------------------------------

_pjsip_users_lock = threading.Lock()


def set_endpoint_srtp_strict(ext: str):
    """Switch a user's endpoint to strict SRTP-SDES (offers RTP/SAVP).

    Endpoints default to *optimistic* SDES, which offers RTP/AVP + a=crypto so app
    builds without SRTP keep working — but Linphone only encrypts when offered
    RTP/SAVP, so on optimistic endpoints even SRTP-capable builds get plain audio.
    App builds that connect over TLS send "srtp": true on /register, and only then
    do we make that user's endpoint strict (2026-11-24). Idempotent; reloads PJSIP
    only when the file actually changes (reload is safe: no transport allow_reload).
    """
    ext = re.sub(r"[^A-Za-z0-9_]", "", ext)
    if not ext:
        return
    with _pjsip_users_lock:
        with open(PJSIP_USERS_FILE) as f:
            text = f.read()
        # Edit only this user's endpoint block: the one whose header is "[ext]" and
        # whose first line is "type=endpoint" (the auth/aor blocks are separate).
        blocks = re.split(r"(?m)^(?=\[)", text)
        n = 0
        for i, blk in enumerate(blocks):
            if (blk.startswith(f"[{ext}]\ntype=endpoint\n")
                    and "media_encryption_optimistic=yes\n" in blk):
                blocks[i] = blk.replace("media_encryption_optimistic=yes\n",
                                        "media_encryption_optimistic=no\n", 1)
                n = 1
                break
        new = "".join(blocks)
        if n == 0:
            return   # already strict, or endpoint not found
        with open(PJSIP_USERS_FILE, "w") as f:
            f.write(new)
    result = subprocess.run(
        ["asterisk", "-rx", "module reload res_pjsip.so"],
        capture_output=True, text=True, timeout=10
    )
    log.info("SRTP strict for %s: %s", ext, (result.stdout + result.stderr).strip())


def provision_pjsip_user(ext: str, password: str):
    """Append a PJSIP endpoint/auth/aor block and reload res_pjsip."""
    # AOR name MUST match the extension username (To-header in REGISTER).
    # Asterisk PJSIP maps incoming REGISTER to AOR by matching the To username.
    # qualify_frequency=60: without this, a dead/stale contact (app killed, network
    # change) is only discovered when a real call tries to use it and the AMI
    # Originate silently fails — the phone just stays stuck on the "Connecting"
    # screen. OPTIONS pings every 60s let Asterisk mark the contact unavailable
    # ahead of time instead of during a live call.
    block = (
        f"\n[{ext}]\n"
        f"type=endpoint\n"
        # SRTP-SDES for app builds that connect over TLS (2026-11-24); optimistic so
        # older builds on plain TCP still get (unencrypted) audio.
        f"media_encryption=sdes\n"
        f"media_encryption_optimistic=yes\n"
        f"context=vocaguard-user\n"
        f"auth=auth_{ext}\n"
        f"aors={ext}\n"
        f"allow=!all,opus,ulaw,alaw\n"
        f"direct_media=no\n"
        f"force_rport=yes\n"
        f"rewrite_contact=yes\n"
        # rtp_symmetric: send RTP back to the address/port the phone's RTP actually
        # comes FROM, not the (often wrong) address in its SDP. On cellular CGNAT the
        # carrier rebinds the phone's RTP port mid-call (Doze, radio sleep, handover);
        # without this, Asterisk keeps sending audio to the stale port and the call
        # goes silent until the path re-learns — the "audio drops then comes back"
        # mid-call symptom reported 2026-10-25. Required for reliable mobile audio.
        f"rtp_symmetric=yes\n"
        # rtp_keepalive: keepalive RTP during silence keeps the media pinhole open
        # so audio doesn't drop out after a quiet moment mid-call.
        f"rtp_keepalive=5\n"
        f"\n[auth_{ext}]\n"
        f"type=auth\n"
        f"auth_type=userpass\n"
        f"username={ext}\n"
        f"password={password}\n"
        f"\n[{ext}]\n"
        f"type=aor\n"
        f"max_contacts=1\n"
        f"remove_existing=yes\n"
        f"qualify_frequency=60\n"
        # qualify_timeout=10 (was 3): a phone dozing on LTE routinely can't answer the
        # OPTIONS ping within 3s, so Asterisk marked the contact Unreachable and dropped
        # it mid-session. 10s tolerates normal mobile radio latency without flapping.
        f"qualify_timeout=10\n"
    )
    with _pjsip_users_lock:
        with open(PJSIP_USERS_FILE, "a") as f:
            f.write(block)

    result = subprocess.run(
        ["asterisk", "-rx", "module reload res_pjsip.so"],
        capture_output=True, text=True, timeout=10
    )
    log.info("PJSIP reload for %s: %s", ext, (result.stdout + result.stderr).strip())

# ---------------------------------------------------------------------------
# AMI helpers
# ---------------------------------------------------------------------------

def _ami_recv(s: socket.socket) -> str:
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = s.recv(4096)
        if not chunk:
            break
        buf += chunk
    return buf.decode(errors="replace")


def ami_originate(orig_channel: str, orig_caller: str, sip_extension: str, user_phone: str,
                  caller_is_contact: bool = False):
    """Originate a call to the user's SIP extension and bridge with waiting channel."""
    # Sanitize at the sink too: these values come from the app request body.
    if not _CHANNEL_RE.match(orig_channel):
        raise ValueError("invalid channel")
    orig_caller   = _safe_callerid(orig_caller) or "anonymous"
    user_phone    = _safe_callerid(user_phone)
    sip_extension = re.sub(r"[^A-Za-z0-9_]", "", sip_extension)
    s = socket.create_connection((AMI_HOST, AMI_PORT), timeout=15)
    try:
        s.recv(1024)
        s.sendall(
            f"Action: Login\r\nUsername: {AMI_USER}\r\nSecret: {AMI_SECRET}\r\n\r\n"
            .encode()
        )
        _ami_recv(s)

        # Mark incoming channel as accepted so dialplan skips EAGI
        s.sendall(
            f"Action: Setvar\r\nChannel: {orig_channel}\r\n"
            f"Variable: VG_ACCEPTED\r\nValue: 1\r\n\r\n"
            .encode()
        )
        _ami_recv(s)

        s.sendall(
            f"Action: Originate\r\n"
            f"Channel: PJSIP/{sip_extension}\r\n"
            f"Context: vocaguard-user\r\n"
            f"Exten: s\r\nPriority: 1\r\n"
            f"Variable: ORIG_CHANNEL={orig_channel}\r\n"
            f"Variable: ORIG_CALLER={orig_caller}\r\n"
            f"Variable: USER_PHONE={user_phone}\r\n"
            f"Variable: CALLER_KNOWN={1 if caller_is_contact else 0}\r\n"
            f"Variable: PJSIP_HEADER(add,Call-Info)=<urn:ietf:params:answer-after=0>\r\n"
            f"CallerID: {orig_caller}\r\n"
            f"Timeout: 30000\r\nAsync: yes\r\n\r\n"
            .encode()
        )
        resp = _ami_recv(s)
        s.sendall(b"Action: Logoff\r\n\r\n")
    finally:
        s.close()

    if "Response: Error" in resp:
        raise RuntimeError(f"AMI error: {resp[:200]}")



# ---------------------------------------------------------------------------
# Caregiver call alert helpers
# ---------------------------------------------------------------------------

def generate_alert_audio(scam_type: str, confidence_pct: int, senior_name: str) -> str:
    import tempfile, subprocess, os
    msg = (
        f"VocaGuard alert. {senior_name}'s phone detected a {scam_type} "
        f"with {confidence_pct} percent confidence. "
        "Please check on them. This is an automated alert from VocaGuard."
    )
    raw_wav = tempfile.mktemp(suffix="_raw.wav", dir="/tmp")
    final_wav = tempfile.mktemp(suffix="_alert.wav", dir="/tmp")
    try:
        subprocess.run(
            ["/usr/bin/espeak-ng", "-w", raw_wav, msg],
            check=True, timeout=15, capture_output=True
        )
        subprocess.run(
            ["/usr/bin/sox", raw_wav, "-r", "8000", "-c", "1",
             "-e", "signed-integer", "-b", "16", final_wav],
            check=True, timeout=15, capture_output=True
        )
    finally:
        if os.path.exists(raw_wav):
            os.remove(raw_wav)
    return final_wav[:-4]


def ami_originate_caregiver(caregiver_number: str, alert_file_no_ext: str):
    s = socket.create_connection((AMI_HOST, AMI_PORT), timeout=15)
    try:
        s.recv(1024)
        s.sendall(
            f"Action: Login\r\nUsername: {AMI_USER}\r\nSecret: {AMI_SECRET}\r\n\r\n"
            .encode()
        )
        _ami_recv(s)
        s.sendall(
            f"Action: Originate\r\n"
            f"Channel: PJSIP/{_normalize_phone(caregiver_number)}@didww-trunk\r\n"
            f"Context: caregiver-alert\r\n"
            f"Exten: s\r\nPriority: 1\r\n"
            f"Variable: ALERT_FILE={alert_file_no_ext}\r\n"
            f"CallerID: VocaGuard Alert <{DID_NUMBER}>\r\n"
            f"Timeout: 45000\r\nAsync: yes\r\n\r\n"
            .encode()
        )
        resp = _ami_recv(s)
        s.sendall(b"Action: Logoff\r\n\r\n")
    finally:
        s.close()
    if "Response: Error" in resp:
        raise RuntimeError(f"AMI caregiver originate error: {resp[:200]}")

def ami_hangup(channel: str, sip_extension: str):
    """Hang up the incoming channel and the user's SIP extension channels."""
    s = socket.create_connection((AMI_HOST, AMI_PORT), timeout=15)
    try:
        s.recv(1024)
        s.sendall(
            f"Action: Login\r\nUsername: {AMI_USER}\r\nSecret: {AMI_SECRET}\r\n\r\n"
            .encode()
        )
        _ami_recv(s)

        s.sendall(f"Action: Hangup\r\nChannel: {channel}\r\n\r\n".encode())
        _ami_recv(s)

        # Hang up user's SIP extension channels
        s.sendall(b"Action: CoreShowChannels\r\n\r\n")
        raw = b""
        while True:
            chunk = s.recv(4096)
            if not chunk:
                break
            raw += chunk
            if b"EventList: Complete" in raw or b"\r\n\r\n" in raw[-20:]:
                break

        prefix = f"PJSIP/{sip_extension}-"
        for line in raw.decode(errors="replace").splitlines():
            if line.startswith(f"Channel: {prefix}"):
                ch = line.split(": ", 1)[1].strip()
                s.sendall(f"Action: Hangup\r\nChannel: {ch}\r\n\r\n".encode())
                _ami_recv(s)

        s.sendall(b"Action: Logoff\r\n\r\n")
    finally:
        s.close()

def ami_reject(channel: str) -> None:
    """End a still-ringing incoming call the user declined. Cause 17 (user busy),
    so the caller gets a busy tone instead of ringing on until they give up
    (2026-12-27: callers kept ringing 16-22 s after Decline). Best-effort."""
    try:
        with _accepted_channels_lock:
            if channel in _accepted_channels:
                return                       # accepted after all: never cut a live call
        s = socket.create_connection((AMI_HOST, AMI_PORT), timeout=10)
        try:
            s.recv(1024)
            s.sendall(f"Action: Login\r\nUsername: {AMI_USER}\r\nSecret: {AMI_SECRET}\r\n\r\n".encode())
            _ami_recv(s)
            s.sendall(f"Action: Hangup\r\nChannel: {channel}\r\nCause: 17\r\n\r\n".encode())
            resp = _ami_recv(s)
            s.sendall(b"Action: Logoff\r\n\r\n")
        finally:
            s.close()
        log.info("Declined → caller hung up: %s (%s)", channel,
                 "ok" if "Response: Success" in resp else resp.strip().replace("\r\n", " | ")[:120])
    except Exception as e:
        log.warning("ami_reject(%s) failed: %s", channel, e)


def ami_channel_exists(channel: str) -> bool:
    """Check whether an Asterisk channel is still alive via AMI Status.

    Guards /accept-call against bridging into a call whose caller already hung
    up (e.g. user answers the still-ringing app screen minutes later). On any
    AMI failure, err on the side of True so a transient AMI hiccup can't block
    a legitimate accept.
    """
    try:
        s = socket.create_connection((AMI_HOST, AMI_PORT), timeout=5)
        try:
            s.recv(1024)
            s.sendall(
                f"Action: Login\r\nUsername: {AMI_USER}\r\nSecret: {AMI_SECRET}\r\n\r\n"
                .encode()
            )
            _ami_recv(s)
            s.sendall(f"Action: Status\r\nChannel: {channel}\r\n\r\n".encode())
            resp = _ami_recv(s)
            s.sendall(b"Action: Logoff\r\n\r\n")
        finally:
            s.close()
        # Only an explicit "No such channel" means the caller is gone. Any other
        # error (e.g. "Permission denied" — this AMI user has had class quirks,
        # see notify_incoming.py's CoreShowChannels note) must NOT block accepts.
        if "Response: Error" in resp and "No such channel" in resp:
            return False
        return True
    except Exception as e:
        log.warning("ami_channel_exists(%s) check failed, assuming alive: %s", channel, e)
        return True


def _ami_originate_safe(channel, caller, sip_ext, phone, caller_is_contact=False):
    """Wrapper that logs errors from ami_originate without crashing the server."""
    try:
        ami_originate(channel, caller, sip_ext, phone, caller_is_contact)
        log.info("Bridge originated: %s → %s (user=%s)", channel, sip_ext, phone)
    except Exception as e:
        log.error("ami_originate error: %s", e)

# Channels already accepted (AMI Originate started), so a duplicate /accept-call
# for the same channel — e.g. a double-tap on Accept, or a client retry that
# raced a slow-but-successful first request — is a no-op instead of ringing the
# user's phone a second time. Cleared on /hangup.
#
# IMPORTANT: entries carry a timestamp and expire after _ACCEPTED_TTL. Asterisk
# channel names (PJSIP/didww-trunk-0000NNNN) are NOT globally unique — the counter
# resets to 0 whenever Asterisk restarts (nightly unattended-upgrades), while this
# process keeps running. Without a TTL, a channel ID reused the next day matched a
# stale entry from a prior call, so the user's Accept was wrongly rejected as a
# duplicate and the call never bridged (observed 2026-08-23, first morning calls
# after the ~06:55 Asterisk restart). A genuine double-tap/retry happens within
# seconds, so a short TTL still de-dupes real duplicates while letting a reused ID
# a day later bridge normally.
_ACCEPTED_TTL = 90.0  # seconds
_accepted_channels: dict[str, float] = {}   # channel -> time.monotonic() when accepted
_accepted_channels_lock = threading.Lock()


# ---------------------------------------------------------------------------
# HTTP handler
# ---------------------------------------------------------------------------

# /org/join brute-force guard: at most ORG_JOIN_MAX_FAILS wrong codes per number per hour.
ORG_JOIN_MAX_FAILS = 10
_org_join_fails: dict[str, list[float]] = {}
_org_join_lock = threading.Lock()


def _org_join_allowed(phone: str) -> bool:
    now = time.time()
    with _org_join_lock:
        recent = [t for t in _org_join_fails.get(phone, []) if now - t < 3600]
        _org_join_fails[phone] = recent
        return len(recent) < ORG_JOIN_MAX_FAILS


def _org_join_failed(phone: str) -> None:
    with _org_join_lock:
        _org_join_fails.setdefault(phone, []).append(time.time())


class Handler(BaseHTTPRequestHandler):

    # Don't advertise the Python/BaseHTTP version in the Server header (audit finding 10).
    server_version = "VocaGuard"
    sys_version = ""

    def _auth_ok(self) -> bool:
        return self.headers.get("Authorization", "") == f"Bearer {EXPECTED_SECRET}"

    def _user_token(self) -> str:
        return self.headers.get("X-VG-Auth", "").strip()

    def _caller_ok(self, phone: str) -> bool:
        """May this request act for `phone`? Accounts with an auth token need it;
        legacy accounts (and requests naming no user) only while legacy is allowed."""
        if phone and auth_token_valid(phone, self._user_token()):
            touch_last_seen(phone)
            return True
        if phone and user_has_auth(phone):
            return False
        ok = legacy_allowed()
        if ok and phone:
            touch_last_seen(phone)
        return ok

    def _deny(self, what: str, phone: str = ""):
        log.warning("%s: unauthorized for %s from %s", what, _safe_callerid(phone) or "-",
                    self.client_address[0])
        self._send(401, {"error": "unauthorized"})

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", 0))
        return json.loads(self.rfile.read(length).decode())

    def _send(self, code: int, body: dict | None = None):
        self.send_response(code)
        if body is not None:
            payload = json.dumps(body).encode()
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)
        else:
            self.end_headers()

    def _dash_host(self) -> str:
        return self.headers.get("Host", "").split(":")[0].strip().lower()

    def _is_dashboard(self) -> bool:
        return self._dash_host() in DASH_UPSTREAMS

    def _proxy_dashboard(self):
        """Forward a dashboard.vocaguard.com request to the dashboard service.
        X-Forwarded-For is overwritten (never trusted from the client)."""
        import http.client
        try:
            length = int(self.headers.get("Content-Length", 0) or 0)
        except ValueError:
            length = -1
        if length < 0 or length > DASH_MAX_BODY:
            self._send(413, {"error": "too large"})
            return
        body = self.rfile.read(length) if length else None
        headers = {h: self.headers[h] for h in DASH_FWD_HEADERS if self.headers.get(h)}
        headers["X-Forwarded-For"] = self.client_address[0]
        host = self._dash_host()
        headers["Host"] = host
        conn = None
        try:
            conn = http.client.HTTPConnection(*DASH_UPSTREAMS[host], timeout=30)
            conn.request(self.command, self.path, body=body, headers=headers)
            resp = conn.getresponse()
            data = resp.read()
            status, resp_headers = resp.status, resp.getheaders()
        except Exception as e:
            log.warning("dashboard proxy: %s", type(e).__name__)
            self._send(502, {"error": "dashboard unavailable"})
            return
        finally:
            if conn:
                conn.close()
        self.send_response(status)
        for k, v in resp_headers:
            if k.lower() not in DASH_HOP_HEADERS:
                self.send_header(k, v)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        if self.command != "HEAD":
            self.wfile.write(data)

    def do_HEAD(self):
        if self._is_dashboard():
            self._proxy_dashboard()
        else:
            self._send(404)

    def do_POST(self):
        if self._is_dashboard():
            self._proxy_dashboard()
            return
        if not self._auth_ok():
            self._send(403)
            return

        if self.path == "/register":
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                fcm   = data.get("fcm_token", "").strip()
                if not phone or not fcm:
                    self._send(400, {"error": "phone_number and fcm_token required"})
                    return
                allowed, issue, err = register_auth_decision(
                    phone, fcm, data.get("ticket", ""), self._user_token(),
                    new_app=bool(data.get("auth_v")))
                if not allowed:
                    log.warning("register: %s for %s from %s", err, _safe_callerid(phone),
                                self.client_address[0])
                    self._send(401, {"error": err})
                    return
                result = register_user(phone, fcm, srtp=data.get("srtp") is True)
                set_user_language(phone, data.get("language"))
                touch_last_seen(phone)
                try:
                    oc = db_connect()
                    try:
                        result.update(org_store.register_fields(oc, phone))
                    finally:
                        oc.close()
                except Exception as e:
                    log.warning("register: org lookup failed: %s", e)
                if issue:
                    result["auth_token"] = issue_auth_token(phone)
                    log.info("register: auth token issued for %s", _safe_callerid(phone))
                self._send(200, result)
            except Exception as e:
                log.error("register error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/verify-number/sms":
            # Text a 6-digit code to the number (manual entry, or re-claiming an
            # existing account on a new install). Always 200 for an allowed number so
            # the response doesn't reveal whether the number has an account.
            try:
                data  = self._read_json()
                phone = _normalize_phone(data.get("phone_number", ""))
                fcm   = data.get("fcm_token", "").strip()
                if not phone or not fcm:
                    self._send(400, {"error": "phone_number and fcm_token required"})
                    return
                if not sms_destination_ok(phone):
                    self._send(400, {"error": "unsupported_number"})
                    return
                if not _sms_allowed(phone, self.client_address[0]):
                    log.warning("verify sms: rate limit for %s from %s", phone, self.client_address[0])
                    self._send(429, {"error": "rate_limited"})
                    return
                send_sms_code(phone, fcm)
                self._send(200, {"sent": True, "ttl": SMS_CODE_TTL})
            except Exception as e:
                log.error("verify-number/sms error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/verify-number/sms-check":
            try:
                data  = self._read_json()
                phone = _normalize_phone(data.get("phone_number", ""))
                fcm   = data.get("fcm_token", "").strip()
                status = check_sms_code(phone, fcm, data.get("code", "")) if phone and fcm else "expired"
                if status == "ok":
                    self._send(200, {"ticket": make_ticket(phone, fcm, "sms")})
                else:
                    log.info("verify sms-check: %s for %s", status, _safe_callerid(phone))
                    self._send(400, {"error": status})
            except Exception as e:
                log.error("verify-number/sms-check error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/verify-number/start":
            # Onboarding "detect my number": bind a nonce to the caller's fcm_token.
            try:
                data = self._read_json()
                fcm  = data.get("fcm_token", "").strip()
                if not fcm:
                    self._send(400, {"error": "fcm_token required"})
                    return
                self._send(200, create_verify_session(fcm))
            except Exception as e:
                log.error("verify-number/start error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/register-token":
            # Accepts JSON {phone_number, fcm_token} or legacy raw token string
            try:
                length = int(self.headers.get("Content-Length", 0))
                raw = self.rfile.read(length)
                try:
                    data  = json.loads(raw.decode())
                    phone = data.get("phone_number", "").strip()
                    fcm   = data.get("fcm_token", "").strip()
                    # The single-user fallback file (TOKEN_FILE) receives alerts for
                    # every call that matches no user, so requests may no longer
                    # overwrite it (audit finding 3). Only registered users' tokens
                    # get updated; none of these fallback writes happened in the
                    # 30 days before this change.
                    if phone and fcm and not self._caller_ok(phone):
                        self._deny("register-token", phone)
                        return
                    # An account without a token has no secret, so _caller_ok lets
                    # anyone through. Moving its pushes to a different device would
                    # hand that device the user's calls: refuse (2026-12-02). Only a
                    # new build, which holds a token, may switch devices.
                    if (phone and fcm and not user_has_auth(phone)
                            and stored_fcm_differs(phone, fcm)):
                        log.warning("register-token: legacy account %s, new device token refused from %s",
                                    _safe_callerid(phone), self.client_address[0])
                        self._send(401, {"error": "unauthorized"})
                        return
                    if phone and fcm:
                        if not update_fcm_token(phone, fcm):
                            log.warning("register-token: unknown phone %s, ignored", _safe_callerid(phone))
                        else:
                            set_user_language(phone, data.get("language"))
                    elif fcm:
                        log.warning("register-token: token without phone, ignored")
                except (json.JSONDecodeError, AttributeError):
                    log.warning("register-token: legacy raw-token request, ignored")
                self._send(200)
            except Exception as e:
                log.error("register-token error: %s", e)
                self._send(500)

        elif self.path == "/accept-call":
            try:
                data    = self._read_json()
                channel = data.get("channel", "")
                caller  = data.get("caller", "")
                phone   = data.get("phone_number", "").strip()
                # App build 50+: caller is in the user's contacts → no paid streaming STT.
                caller_is_contact = data.get("caller_is_contact") is True

                if not _CHANNEL_RE.match(channel):
                    self._send(400, {"error": "invalid channel"})
                    return
                if not self._caller_ok(phone):
                    self._deny("accept-call", phone)
                    return
                # A token holder may only answer calls that were pushed to them.
                if user_has_auth(phone) and not channel_belongs_to(channel, phone):
                    log.warning("accept-call: %s was not pushed to %s", channel, _safe_callerid(phone))
                    self._send(403, {"error": "not_your_call"})
                    return

                # Caller may have hung up while the app was still ringing (the
                # dialplan's 60s window expired, or they gave up). Answering a
                # dead channel used to bridge the user into a 1-second phantom
                # call (2026-08-02); tell the app the call is gone instead.
                if not ami_channel_exists(channel):
                    log.warning("accept-call: channel %s is gone (caller hung up)", channel)
                    record_call_event(channel, "accepted_at", "gone")
                    self._send(410, {"error": "call_gone"})
                    return

                user    = get_user_by_phone(phone) if phone else None
                sip_ext = user["sip_extension"] if user else "vocaguard"  # single-user fallback

                now = time.monotonic()
                with _accepted_channels_lock:
                    # Drop expired entries so a channel ID reused after an Asterisk
                    # restart is not mistaken for a still-active accept.
                    for ch, ts in list(_accepted_channels.items()):
                        if now - ts >= _ACCEPTED_TTL:
                            del _accepted_channels[ch]
                    prev = _accepted_channels.get(channel)
                    already_accepted = prev is not None and (now - prev) < _ACCEPTED_TTL
                    if not already_accepted:
                        _accepted_channels[channel] = now

                # Respond 200 immediately so the Android client doesn't time out and
                # retry — a duplicate request would trigger a second AMI Originate and
                # a second SIP INVITE (causing a double-ring on the user's phone). The
                # _accepted_channels check above is the actual guard against that: it
                # catches duplicates that reach here as fully legitimate, successful
                # requests (e.g. a double-tap on Accept), not just client retries.
                self._send(200)
                if already_accepted:
                    log.warning("accept-call: duplicate request for %s, ignoring", channel)
                else:
                    record_call_event(channel, "accepted_at", "ok")
                    threading.Thread(
                        target=_ami_originate_safe,
                        args=(channel, caller, sip_ext, phone, caller_is_contact),
                        daemon=True
                    ).start()
            except Exception as e:
                log.error("accept-call error: %s", e)
                self._send(500)

        elif self.path == "/call-event":
            # App ack for call-delivery tracking: {channel, phone_number, event}.
            # Fire-and-forget from the app; always cheap, never affects the call.
            try:
                data    = self._read_json()
                channel = data.get("channel", "")
                phone   = data.get("phone_number", "").strip()
                event   = str(data.get("event", ""))
                column  = CALL_EVENT_COLUMNS.get(event)
                app_build = re.sub(r"[^0-9]", "", str(data.get("app", "")))[:6]
                if not _CHANNEL_RE.match(channel) or not (column or event in ("audio", "quality")):
                    self._send(400, {"error": "invalid"})
                    return
                if not self._caller_ok(phone):
                    self._deny("call-event", phone)
                    return
                # The "quality" report comes at hangup, so a call longer than
                # CHANNEL_TTL was rejected (12-30: two 10-12 min calls lost their
                # report). Reports only write diagnostics, so they get a longer window.
                ttl = REPORT_CHANNEL_TTL if event in ("audio", "quality") else CHANNEL_TTL
                if user_has_auth(phone) and not channel_belongs_to(channel, phone, ttl):
                    self._send(403, {"error": "not_your_call"})
                    return
                if event == "audio":
                    # Printable ASCII only, bounded: it goes into the log as-is.
                    diag = re.sub(r"[^ -~]", "?", str(data.get("diag", "")))[:400]
                    record_call_diag(channel, diag, app_build)
                    level = log.warning if "silenced=true" in diag else log.info
                    level("call audio %s app=%s: %s", channel, app_build or "?", diag)
                elif event == "quality":
                    q = re.sub(r"[^ -~]", "?", str(data.get("diag", "")))[:400]
                    record_call_quality(channel, q, app_build)
                    level = log.warning if "gapsIn=0" not in q or "gapsOut=0" not in q else log.info
                    level("call quality %s app=%s: %s", channel, app_build or "?", q)
                else:
                    record_call_event(channel, column)
                    if app_build:
                        record_call_diag_build(channel, app_build)
                    if event == "declined":
                        # The app only drops its own ring; end the caller's leg too.
                        threading.Thread(target=ami_reject, args=(channel,), daemon=True).start()
                self._send(200)
            except Exception as e:
                log.error("call-event error: %s", e)
                self._send(500)

        elif self.path == "/hangup":
            try:
                data    = self._read_json()
                channel = data.get("channel", "")
                phone   = data.get("phone_number", "").strip()

                if not _CHANNEL_RE.match(channel):
                    self._send(400, {"error": "invalid channel"})
                    return
                if not self._caller_ok(phone):
                    self._deny("hangup", phone)
                    return
                if user_has_auth(phone) and not channel_belongs_to(channel, phone):
                    log.warning("hangup: %s was not pushed to %s", channel, _safe_callerid(phone))
                    self._send(403, {"error": "not_your_call"})
                    return

                user    = get_user_by_phone(phone) if phone else None
                sip_ext = user["sip_extension"] if user else "vocaguard"

                with _accepted_channels_lock:
                    _accepted_channels.pop(channel, None)

                ami_hangup(channel, sip_ext)
                log.info("Hangup: %s (user=%s ext=%s)", channel, phone, sip_ext)
                self._send(200)
            except Exception as e:
                log.error("hangup error: %s", e)
                self._send(500)


        elif self.path == "/call_caregiver":
            try:
                data       = self._read_json()
                caregiver  = data.get("caregiver_number", "").strip()
                scam_type  = data.get("scam_type", "Suspicious Call").strip()
                confidence = int(data.get("confidence_pct", 0))
                senior     = data.get("senior_name", "your family member").strip() or "your family member"
                if not self._caller_ok(data.get("phone_number", "").strip()):
                    self._deny("call_caregiver", data.get("phone_number", ""))
                    return
                to_number = _caregiver_dest(caregiver)
                if not to_number:
                    self._send(400, {"error": "valid caregiver_number required"})
                    return
                if not _alert_allowed("call", to_number):
                    log.warning("call_caregiver: rate limit hit for %s", to_number)
                    self._send(429, {"error": "rate limited"})
                    return
                # Always our own Twilio number: the caller ID used to come from the
                # request body (spoofable). Text fields are length-capped and
                # XML-escaped before going into TwiML, so they can't inject verbs
                # like <Dial> (audit finding 4).
                from xml.sax.saxutils import escape as _xml_escape
                caller_id  = TWILIO_NUMBER
                senior     = _xml_escape(senior[:40])
                scam_type  = _xml_escape(scam_type[:40])
                confidence = max(0, min(100, confidence))
                log.info("call_caregiver: to=%s", to_number)
                def _do_call():
                    try:
                        from twilio.rest import Client
                        msg = (
                            f"VocaGuard alert. {senior}s phone detected a {scam_type} "
                            f"with {confidence} percent confidence. "
                            "Please check on them. This is an automated alert from VocaGuard."
                        )
                        twiml = (
                            "<Response>"
                            "<Pause length=\"1\"/>"+
                            f"<Say voice=\"alice\">{msg}</Say>"+
                            "<Pause length=\"2\"/>"+
                            f"<Say voice=\"alice\">{msg}</Say>"+
                            "</Response>"
                        )
                        call = Client(TWILIO_SID, TWILIO_TOKEN).calls.create(
                            to=to_number,
                            from_=caller_id,
                            twiml=twiml
                        )
                        log.info("Twilio call SID %s to %s", call.sid, to_number)
                    except Exception as ex:
                        log.error("call_caregiver twilio error: %s", ex)
                threading.Thread(target=_do_call, daemon=True).start()
                self._send(200, {"status": "calling"})
            except Exception as e:
                log.error("call_caregiver error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/alert_caregiver":
            # Send a scam-alert SMS to the caregiver via Twilio. Replaces the
            # app's on-device SEND_SMS (removed to comply with Play's SMS policy —
            # SMS was an optional feature, not core functionality). The app POSTs
            # the caregiver number and the message text; we relay it from the
            # server's Twilio number.
            try:
                data      = self._read_json()
                caregiver = data.get("caregiver_number", "").strip()
                message   = data.get("message", "").strip()
                if not self._caller_ok(data.get("phone_number", "").strip()):
                    self._deny("alert_caregiver", data.get("phone_number", ""))
                    return
                to_number = _caregiver_dest(caregiver)
                if not to_number or not message:
                    self._send(400, {"error": "valid caregiver_number and message required"})
                    return
                # Only VocaGuard alerts, and no links: this relay used to send any
                # text to any number from our Twilio number (audit finding 4).
                # The app always prefixes its alerts with "[VocaGuard]".
                if not message.startswith("[VocaGuard]") or _URL_RE.search(message):
                    log.warning("alert_caregiver: rejected message to %s", to_number)
                    self._send(400, {"error": "message not allowed"})
                    return
                if not _alert_allowed("sms", to_number):
                    log.warning("alert_caregiver: rate limit hit for %s", to_number)
                    self._send(429, {"error": "rate limited"})
                    return
                def _do_sms():
                    try:
                        sms = sms_sender.send(to_number, message[:320])
                        log.info("Twilio SMS SID %s to %s", sms.sid, to_number)
                    except Exception as ex:
                        log.error("alert_caregiver twilio error: %s", ex)
                threading.Thread(target=_do_sms, daemon=True).start()
                self._send(200, {"status": "sms_queued"})
            except Exception as e:
                log.error("alert_caregiver error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/check-link":
            # Links found in an incoming message (MessagingScamDetectorService).
            # Only the links are sent, never the message text or its sender.
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                urls  = data.get("urls") or []
                if not phone or not isinstance(urls, list):
                    self._send(400, {"error": "phone_number and urls required"})
                    return
                # Registered users only (old-build trust would let any made-up
                # number through, and each one could spend Web Risk calls).
                if get_user_by_phone(phone) is None or not self._caller_ok(phone):
                    self._deny("check-link", phone)
                    return
                if not _link_allowed(_normalize_phone(phone)):
                    self._send(429, {"error": "rate_limited"})
                    return
                results = [check_link(str(u)) for u in urls[:LINK_MAX_PER_REQ] if u]
                self._send(200, {"results": results})
            except Exception as e:
                log.error("check-link error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/report-link":
            # "Report as scam" on a link warning. Counts toward the community verdict
            # (LINK_REPORTS_NEEDED different users); the reporter isn't stored.
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                url   = str(data.get("url", "")).strip()
                if not phone or not url or len(url) > 2048:
                    self._send(400, {"error": "phone_number and url required"})
                    return
                if get_user_by_phone(phone) is None or not self._caller_ok(phone):
                    self._deny("report-link", phone)
                    return
                if not _link_allowed("report:" + _normalize_phone(phone)):
                    self._send(429, {"error": "rate_limited"})
                    return
                self._send(200, {"recorded": report_link(url, phone)})
            except Exception as e:
                log.error("report-link error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/call-feedback":
            # "Was this a scam?" from the app (2026-12-13): "It was a scam" on the
            # post-call "checked" notification (missed scam) or "Not a scam" on an
            # alert (false alarm). Stored without the user's or caller's number: only
            # the label, where it came from, the alert type and a keyed caller hash
            # (to spot repeat callers). Used for the weekly accuracy report.
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                label = data.get("label", "")
                if label not in ("scam", "not_scam"):
                    self._send(400, {"error": "bad label"})
                    return
                if not self._caller_ok(phone):
                    self._deny("call-feedback", phone)
                    return
                caller = re.sub(r"[^0-9]", "", data.get("caller", ""))[-9:]
                ch = hmac.new(_auth_key(), b"fbcaller|" + caller.encode(), hashlib.sha256).hexdigest()[:24]                     if caller else None
                conn = db_connect()
                conn.execute("CREATE TABLE IF NOT EXISTS call_feedback (id INTEGER PRIMARY KEY AUTOINCREMENT, "
                             "ts REAL NOT NULL, label TEXT NOT NULL, source TEXT, scam_type TEXT, caller_hash TEXT)")
                conn.execute("INSERT INTO call_feedback (ts, label, source, scam_type, caller_hash) VALUES (?, ?, ?, ?, ?)",
                             (time.time(), label, str(data.get("source", ""))[:20],
                              str(data.get("scam_type", ""))[:40] or None, ch))
                conn.commit()
                try:
                    org_store.apply_feedback(conn, phone, label, data.get("caller", ""),
                                             data.get("scam_type"))
                except Exception as e:
                    log.warning("call-feedback: alert update failed: %s", e)
                conn.close()
                log.info("call-feedback: %s (%s)", label, data.get("source", ""))
                self._send(200, {"status": "ok"})
            except Exception as e:
                log.error("call-feedback error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path in ("/org/join", "/org/leave", "/org/status"):
            # Organizations (2026-12-14): an employee joins their company's plan with
            # an invite code; the company pays per seat. See org_store.py.
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                if not phone:
                    self._send(400, {"error": "phone_number required"})
                    return
                if not self._caller_ok(phone):
                    self._deny(self.path, phone)
                    return
                conn = db_connect()
                try:
                    if self.path == "/org/join":
                        if not _org_join_allowed(phone):
                            log.warning("org/join: rate limit for %s", _safe_callerid(phone))
                            self._send(429, {"error": "rate_limited"})
                            return
                        r = org_store.join_org(conn, phone, data.get("code", ""))
                        if r["ok"]:
                            log.info("org/join: %s joined org %s", _safe_callerid(phone), r["org_id"])
                            self._send(200, {"status": "ok", "org": {"name": r["org_name"],
                                                                     "seat_active": True}})
                        else:
                            _org_join_failed(phone)
                            log.info("org/join: %s refused (%s)", _safe_callerid(phone), r["error"])
                            self._send({"no_user": 404, "bad_code": 404, "expired": 410,
                                        "org_suspended": 403, "seats_full": 409,
                                        "other_org": 409}[r["error"]], {"error": r["error"]})
                    elif self.path == "/org/leave":
                        left = org_store.leave_org(conn, phone)
                        log.info("org/leave: %s left=%s", _safe_callerid(phone), left)
                        self._send(200, {"status": "ok", "left": left})
                    else:
                        m = org_store.membership(conn, phone)
                        self._send(200, {"org": {"name": m["org_name"],
                                                 "seat_active": m["seat_active"]} if m else None})
                finally:
                    conn.close()
            except Exception as e:
                log.error("%s error: %s", self.path, e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/report-scam":
            try:
                data   = self._read_json()
                number = data.get("number", "").strip()
                stype  = data.get("type", "UNKNOWN").strip()
                reporter = data.get("reporter", "").strip()
                if not number:
                    self._send(400, {"error": "number required"})
                    return
                if not self._caller_ok(reporter):
                    self._deny("report-scam", reporter)
                    return
                conn = db_connect()
                conn.execute(
                    "INSERT INTO community_blocklist (phone_number, scam_type, reported_by) "
                    "VALUES (?, ?, ?) "
                    "ON CONFLICT(phone_number) DO UPDATE SET "
                    "report_count = report_count + 1, scam_type = excluded.scam_type",
                    (number, stype, reporter)
                )
                conn.commit()
                count = conn.execute("SELECT COUNT(*) FROM community_blocklist").fetchone()[0]
                conn.close()
                log.info("Scam reported: %s type=%s by=%s (total=%d)", number, stype, reporter, count)
                self._send(200, {"status": "reported", "total": count})
            except Exception as e:
                log.error("report-scam error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/remove-scam":
            try:
                data   = self._read_json()
                number = data.get("number", "").strip()
                reporter = data.get("reporter", "").strip()
                if not number:
                    self._send(400, {"error": "number required"})
                    return
                if not self._caller_ok(reporter):
                    self._deny("remove-scam", reporter)
                    return
                conn = db_connect()
                # A user can only withdraw their own report; this used to delete
                # any number for anyone (audit finding 5). Same response either
                # way, so the app's behavior is unchanged.
                cur = conn.execute(
                    "DELETE FROM community_blocklist WHERE phone_number = ? "
                    "AND reported_by = ? AND reported_by != ''",
                    (number, reporter)
                )
                conn.commit()
                removed = cur.rowcount
                conn.close()
                log.info("Scam removal: %s by=%s removed=%d", number, reporter, removed)
                self._send(200, {"status": "removed", "number": number})
            except Exception as e:
                log.error("remove-scam error: %s", e)
                self._send(500, {"error": "internal error"})

        elif self.path == "/blocklist":
            try:
                conn = db_connect()
                rows = conn.execute(
                    "SELECT phone_number, scam_type FROM community_blocklist"
                ).fetchall()
                conn.close()
                result = [{"number": r[0], "type": r[1]} for r in rows]
                self._send(200, result)
            except Exception as e:
                log.error("blocklist error: %s", e)
                self._send(500, {"error": "internal error"})

        else:
            self._send(404)

    def do_GET(self):
        if self._is_dashboard():
            self._proxy_dashboard()
            return
        if self.path == "/blocklist":
            try:
                conn = db_connect()
                rows = conn.execute(
                    "SELECT phone_number, scam_type FROM community_blocklist"
                ).fetchall()
                conn.close()
                result = [{"number": r[0], "type": r[1]} for r in rows]
                self._send(200, result)
            except Exception as e:
                log.error("blocklist error: %s", e)
                self._send(500, {"error": "internal error"})
        else:
            self._send(404)

    def do_DELETE(self):
        if not self._auth_ok():
            self._send(403)
            return
        if self.path == "/delete":
            try:
                data  = self._read_json()
                phone = data.get("phone_number", "").strip()
                if not phone:
                    self._send(400, {"error": "phone_number required"})
                    return
                phone = _normalize_phone(phone)
                if not self._caller_ok(phone):
                    self._deny("delete", phone)
                    return
                # Optional "why are you leaving?" answer — saved before the account
                # row goes (it reads the sign-up date), unlinked from the number.
                if data.get("reason"):
                    record_deletion_feedback(phone, str(data.get("reason")), str(data.get("note") or ""))
                found = delete_user(phone)
                if found:
                    log.info("Data deletion complete for %s", phone)
                    self._send(200, {"status": "deleted"})
                else:
                    self._send(404, {"error": "user not found"})
            except Exception as e:
                log.error("delete error: %s", e)
                self._send(500, {"error": "internal error"})
        else:
            self._send(404)

    def log_message(self, fmt, *args):
        log.info("%s - - %s", self.address_string(), fmt % args)


class ReuseHTTPServer(ThreadingMixIn, HTTPServer):
    allow_reuse_address = True
    daemon_threads = True          # so hung request threads don't block shutdown
    request_queue_size = 64        # allow more pending connections

    def get_request(self):
        # The listening socket is wrapped with do_handshake_on_connect=False,
        # so accept() returns immediately without doing the TLS handshake.
        # A stalled handshake previously froze the accept loop (main thread)
        # forever — one port scanner could hang the whole server.
        sock, addr = self.socket.accept()
        sock.settimeout(20)        # bounds handshake AND request reads
        return sock, addr

    def finish_request(self, request, client_address):
        # Runs in the per-connection worker thread (ThreadingMixIn):
        # do the deferred TLS handshake here, where a stall only costs
        # one daemon thread instead of the accept loop.
        try:
            request.do_handshake()
        except Exception as e:
            log.info("TLS handshake failed from %s: %s", client_address[0], e)
            return
        super().finish_request(request, client_address)


if __name__ == "__main__":
    import threading, time, urllib.request

    init_db()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain(CERT_FILE, KEY_FILE)

    # Serve the Let's Encrypt cert to clients that ask for API_DOMAIN via SNI
    # (app builds >= 1.0.5 use the hostname and validate against system CAs).
    # Clients with no matching SNI — old builds hitting the bare IP — fall
    # through to the pinned self-signed cert, so they keep working unchanged.
    # Guarded on file existence: before certbot has issued the cert, behavior
    # is identical to the old single-cert setup.
    # Each domain's context reloads itself when certbot renews the files (checked at
    # most hourly). Before 2026-12-14 the api cert was only read at startup, so a
    # renewal reached the app only if this server happened to restart in time.
    class _ReloadingContext:
        CHECK_EVERY = 3600.0

        def __init__(self, cert, key):
            self.cert, self.key = cert, key
            self.lock = threading.Lock()
            self.mtime, self.ctx, self.checked = None, None, 0.0
            self._load()

        def _load(self):
            m = (os.path.getmtime(self.cert), os.path.getmtime(self.key))
            if m != self.mtime:
                ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
                ctx.load_cert_chain(self.cert, self.key)
                if self.ctx is not None:
                    log.info("TLS: reloaded renewed certificate %s", self.cert)
                self.ctx, self.mtime = ctx, m

        def get(self):
            now = time.monotonic()
            if now - self.checked > self.CHECK_EVERY:
                with self.lock:
                    if now - self.checked > self.CHECK_EVERY:
                        self.checked = now
                        try:
                            self._load()
                        except Exception as e:     # keep serving the old cert
                            log.warning("TLS: reload of %s failed: %s", self.cert, e)
            return self.ctx

    sni_contexts = {}
    for domain, cert, key in ((API_DOMAIN, LE_CERT_FILE, LE_KEY_FILE),
                              (DASH_DOMAIN, DASH_CERT_FILE, DASH_KEY_FILE),
                              (DEMO_DOMAIN, DEMO_CERT_FILE, DEMO_KEY_FILE)):
        if os.path.exists(cert) and os.path.exists(key):
            try:
                sni_contexts[domain] = _ReloadingContext(cert, key)
            except Exception as e:
                log.error("TLS: cannot load %s cert: %s", domain, e)
    if sni_contexts:
        def _sni_callback(sslobj, server_name, _ctx):
            rc = sni_contexts.get((server_name or "").lower())
            if rc is not None:
                sslobj.context = rc.get()
            return None

        context.sni_callback = _sni_callback
        log.info("SNI enabled: %s -> Let's Encrypt certs, bare IP -> self-signed",
                 ", ".join(sni_contexts))

    server = ReuseHTTPServer(("0.0.0.0", 443), Handler)
    server.socket = context.wrap_socket(server.socket, server_side=True,
                                        do_handshake_on_connect=False)

    # --- Watchdog: self-check every 90s, restart if unresponsive ---
    def _watchdog():
        """Periodically probe the server; if it doesn't respond, force exit.
        systemd Restart=always will bring us back up.
        Uses subprocess curl with hard timeout to avoid the watchdog itself
        getting stuck on a hung TLS handshake."""
        failures = 0
        while True:
            time.sleep(90)
            try:
                result = subprocess.run(
                    ["curl", "-sk", "--max-time", "10", "-o", "/dev/null",
                     "-w", "%{http_code}", "https://127.0.0.1:443/"],
                    capture_output=True, text=True, timeout=15
                )
                if result.stdout.strip() in ("404", "200", "403"):
                    failures = 0
                else:
                    raise RuntimeError(f"curl exit={result.returncode}")
            except Exception as e:
                failures += 1
                log.warning("Watchdog: health check failed (%d): %s", failures, e)
                if failures >= 2:
                    log.error("Watchdog: server unresponsive, forcing restart")
                    os._exit(1)  # systemd will restart us

    wd = threading.Thread(target=_watchdog, daemon=True)
    wd.start()

    log.info("Token server started on port 443 (multi-tenant, watchdog enabled)")
    server.serve_forever()
