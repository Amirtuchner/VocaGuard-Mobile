"""Organizations (B2B, 2026-12-14): companies that pay per seat for their people.

Shared by token_server.py (join/leave, register fields, account deletion), the
call detector scam_detector_bg.py (records every scam alert) and org_admin.py
(command-line admin until the web dashboard exists). Everything lives in the
same users.db. The detector runs as the 'asterisk' user, which can write the DB
(root:asterisk 0660 in a 2770 dir), so plain rollback-journal mode, no WAL.

Privacy:
  * Alerts of ordinary (non-organization) users keep NO call text: type, source,
    confidence, a masked caller number and a keyed caller hash only, purged after
    CONSUMER_ALERT_DAYS (same 30 days as the server logs).
  * Members of an organization agreed at join time that their organization sees
    their alerts, including the AI's short reason (organizations.share_reason),
    kept for organizations.alert_retention_days.
  * Deleting an account deletes its membership and its alert rows.
"""

import hashlib
import hmac
import secrets
import sqlite3
import time

DB_PATH = "/opt/vocaguard/data/users.db"
HMAC_KEY_PATH = "/opt/vocaguard/verify_hmac.key"   # same key as caller_spread hashes

CONSUMER_ALERT_DAYS = 30
REASON_MAX_CHARS = 300
CODE_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"   # no 0/O, 1/I/L
ALERT_STATUSES = ("open", "handled", "false_alarm", "missed")
# Scam types the detector produces (llm_judge.ScamType + keyword engine), for filters.
SCAM_TYPES = ("BANK_FRAUD", "SOCIAL_ENGINEERING", "FAMILY_EMERGENCY", "INVESTMENT_SCAM", "PHISHING",
              "TECH_SUPPORT", "IRS_SCAM", "SOCIAL_SECURITY", "ARREST_SCAM", "DELIVERY_SCAM",
              "LOTTERY_PRIZE", "JOB_SCAM", "ROMANCE_SCAM", "INSURANCE", "DONATION_FRAUD", "ROBOCALL",
              "UNKNOWN")


def connect(db_path: str = DB_PATH, timeout: float = 30) -> sqlite3.Connection:
    conn = sqlite3.connect(db_path, timeout=timeout)
    conn.execute(f"PRAGMA busy_timeout={int(timeout * 1000)}")
    return conn


def ensure_tables(conn: sqlite3.Connection) -> None:
    conn.execute("""
        CREATE TABLE IF NOT EXISTS organizations (
            id                   INTEGER PRIMARY KEY AUTOINCREMENT,
            name                 TEXT    NOT NULL,
            seat_limit           INTEGER NOT NULL DEFAULT 5,
            plan                 TEXT    NOT NULL DEFAULT 'pilot',
            status               TEXT    NOT NULL DEFAULT 'active',   -- active | suspended
            share_reason         INTEGER NOT NULL DEFAULT 1,          -- org sees the AI's reason
            alert_retention_days INTEGER NOT NULL DEFAULT 365,
            created_at           REAL    NOT NULL
        )
    """)
    # One organization per phone user. phone_number = users.phone_number (digits).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS org_members (
            phone_number TEXT    PRIMARY KEY,
            org_id       INTEGER NOT NULL,
            role         TEXT    NOT NULL DEFAULT 'member',
            joined_at    REAL    NOT NULL
        )
    """)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_org_members_org ON org_members(org_id)")
    # Dashboard logins (the dashboard itself is step 2).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS org_admins (
            id            INTEGER PRIMARY KEY AUTOINCREMENT,
            org_id        INTEGER NOT NULL,
            email         TEXT    NOT NULL,
            role          TEXT    NOT NULL DEFAULT 'admin',   -- admin | viewer
            totp_secret   TEXT,
            created_at    REAL    NOT NULL,
            last_login_at REAL,
            UNIQUE(org_id, email)
        )
    """)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS org_invites (
            code       TEXT    PRIMARY KEY,
            org_id     INTEGER NOT NULL,
            max_uses   INTEGER,             -- NULL = until seats run out
            uses       INTEGER NOT NULL DEFAULT 0,
            expires_at REAL,                -- NULL = no expiry
            revoked_at REAL,
            created_at REAL    NOT NULL
        )
    """)
    # One row per scam alert (all users; see the privacy notes above).
    conn.execute("""
        CREATE TABLE IF NOT EXISTS alerts (
            id            INTEGER PRIMARY KEY AUTOINCREMENT,
            phone_number  TEXT    NOT NULL,
            org_id        INTEGER,
            created_at    REAL    NOT NULL,
            source        TEXT,      -- keywords-<path> | llm-judge | user_report
            scam_type     TEXT,
            confidence    REAL,
            reason        TEXT,      -- org members only
            caller_masked TEXT,
            caller_hash   TEXT,
            status        TEXT    NOT NULL DEFAULT 'open',
            status_at     REAL,
            status_by     TEXT
        )
    """)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_alerts_org ON alerts(org_id, created_at)")
    conn.execute("CREATE INDEX IF NOT EXISTS idx_alerts_phone ON alerts(phone_number, created_at)")
    conn.execute("""
        CREATE TABLE IF NOT EXISTS org_notify (
            id             INTEGER PRIMARY KEY AUTOINCREMENT,
            org_id         INTEGER NOT NULL,
            kind           TEXT    NOT NULL CHECK (kind IN ('email', 'sms', 'webhook')),
            target         TEXT    NOT NULL,
            min_confidence REAL    NOT NULL DEFAULT 0,
            created_at     REAL    NOT NULL
        )
    """)
    conn.execute("""
        CREATE TABLE IF NOT EXISTS audit_log (
            id         INTEGER PRIMARY KEY AUTOINCREMENT,
            org_id     INTEGER,
            actor      TEXT    NOT NULL,   -- 'app:<masked phone>', 'cli', 'admin:<email>'
            action     TEXT    NOT NULL,
            detail     TEXT,
            created_at REAL    NOT NULL
        )
    """)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_audit_org ON audit_log(org_id, created_at)")
    # Dashboard (step 2): admins sign in with email + a code texted to their phone.
    if "phone" not in [r[1] for r in conn.execute("PRAGMA table_info(org_admins)")]:
        conn.execute("ALTER TABLE org_admins ADD COLUMN phone TEXT")
    # Name the organization gives a member in the dashboard ("Dana, Finance").
    if "label" not in [r[1] for r in conn.execute("PRAGMA table_info(org_members)")]:
        conn.execute("ALTER TABLE org_members ADD COLUMN label TEXT")
    # Step 3 (notifications): per-recipient filters and delivery state.
    _ncols = [r[1] for r in conn.execute("PRAGMA table_info(org_notify)")]
    for col, decl in (("label", "TEXT"), ("enabled", "INTEGER NOT NULL DEFAULT 1"),
                      ("types", "TEXT"),            # comma list of scam types; NULL = all
                      ("include_missed", "INTEGER NOT NULL DEFAULT 1"),
                      ("secret", "TEXT"),           # webhook signing secret
                      ("last_status", "TEXT"), ("last_at", "REAL")):
        if col not in _ncols:
            conn.execute(f"ALTER TABLE org_notify ADD COLUMN {col} {decl}")
    if "language" not in [r[1] for r in conn.execute("PRAGMA table_info(organizations)")]:
        conn.execute("ALTER TABLE organizations ADD COLUMN language TEXT NOT NULL DEFAULT 'he'")
    # Set by notifier.py once deliveries for the alert are queued.
    if "notified_at" not in [r[1] for r in conn.execute("PRAGMA table_info(alerts)")]:
        conn.execute("ALTER TABLE alerts ADD COLUMN notified_at REAL")
    # One row per (alert, recipient); alert_id NULL = a test message from the dashboard.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS notify_deliveries (
            id         INTEGER PRIMARY KEY AUTOINCREMENT,
            alert_id   INTEGER,
            notify_id  INTEGER NOT NULL,
            org_id     INTEGER NOT NULL,
            status     TEXT    NOT NULL DEFAULT 'pending',   -- pending | sent | failed
            attempts   INTEGER NOT NULL DEFAULT 0,
            next_at    REAL    NOT NULL,
            created_at REAL    NOT NULL,
            sent_at    REAL,
            error      TEXT,
            UNIQUE(alert_id, notify_id)
        )
    """)
    conn.execute("CREATE INDEX IF NOT EXISTS idx_deliveries_due ON notify_deliveries(status, next_at)")
    conn.execute("""
        CREATE TABLE IF NOT EXISTS dash_login_codes (
            email      TEXT PRIMARY KEY,
            salt       TEXT NOT NULL,
            code_hash  TEXT NOT NULL,
            created_at REAL NOT NULL,
            attempts   INTEGER NOT NULL DEFAULT 0
        )
    """)
    # Only a hash of the session token is stored.
    conn.execute("""
        CREATE TABLE IF NOT EXISTS dash_sessions (
            token_hash   TEXT PRIMARY KEY,
            email        TEXT NOT NULL,
            admin_id     INTEGER NOT NULL,
            created_at   REAL NOT NULL,
            expires_at   REAL NOT NULL,
            last_seen_at REAL NOT NULL,
            ip           TEXT
        )
    """)
    conn.commit()


# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

def _digits(s) -> str:
    return "".join(c for c in (s or "") if c.isdigit())


def resolve_phone(conn, phone) -> str | None:
    """users.phone_number for a number in any format ("+972…", "05…", digits),
    matched on the last 9 digits like the detector's token lookup. None unless
    exactly one user matches."""
    d = _digits(phone)
    if len(d) < 8:
        return None
    rows = conn.execute("SELECT phone_number FROM users WHERE phone_number LIKE ?",
                        (f"%{d[-9:]}",)).fetchall()
    return rows[0][0] if len(rows) == 1 else None


def mask_phone(number) -> str:
    """'054-XXX-XX67' for Israeli numbers, '+44…23' for foreign, 'hidden' if none."""
    d = _digits(number)
    if len(d) < 7:
        return "hidden"
    if d.startswith("972"):
        local = "0" + d[3:]
    elif d.startswith("0"):
        local = d
    else:
        return f"+{d[:3]}…{d[-2:]}"
    return f"{local[:3]}-XXX-XX{local[-2:]}"


def caller_hash(number, key_path: str = HMAC_KEY_PATH) -> str | None:
    """Keyed hash of the caller (last 9 digits), identical to caller_spread's, so
    an organization can see repeat callers without us storing the number."""
    d = _digits(number)
    if len(d) < 7:
        return None
    try:
        with open(key_path, "rb") as f:
            key = f.read().strip()
    except OSError:
        return None
    return hmac.new(key, f"caller|{d[-9:]}".encode(), hashlib.sha256).hexdigest()[:24]


def normalize_code(code) -> str:
    return "".join(c for c in str(code or "").upper() if c.isalnum())


def format_code(code: str) -> str:
    return f"{code[:4]}-{code[4:]}" if len(code) == 8 else code


def audit(conn, org_id, actor: str, action: str, detail: str = "") -> None:
    conn.execute("INSERT INTO audit_log (org_id, actor, action, detail, created_at) "
                 "VALUES (?, ?, ?, ?, ?)", (org_id, actor, action, detail[:500], time.time()))


# ---------------------------------------------------------------------------
# Organizations, invites, membership
# ---------------------------------------------------------------------------

def create_org(conn, name: str, seat_limit: int = 5, plan: str = "pilot",
               actor: str = "cli") -> int:
    name = (name or "").strip()
    if not name:
        raise ValueError("organization name required")
    if seat_limit < 1:
        raise ValueError("seat_limit must be at least 1")
    cur = conn.execute("INSERT INTO organizations (name, seat_limit, plan, created_at) "
                       "VALUES (?, ?, ?, ?)", (name[:120], seat_limit, plan, time.time()))
    org_id = cur.lastrowid
    audit(conn, org_id, actor, "org_created", f"name={name!r} seats={seat_limit} plan={plan}")
    conn.commit()
    return org_id


def create_invite(conn, org_id: int, max_uses: int | None = None,
                  days: float | None = None, actor: str = "cli") -> str:
    if not conn.execute("SELECT 1 FROM organizations WHERE id=?", (org_id,)).fetchone():
        raise ValueError(f"no organization {org_id}")
    for _ in range(10):
        code = "".join(secrets.choice(CODE_ALPHABET) for _ in range(8))
        try:
            conn.execute("INSERT INTO org_invites (code, org_id, max_uses, expires_at, created_at) "
                         "VALUES (?, ?, ?, ?, ?)",
                         (code, org_id, max_uses,
                          time.time() + days * 86400 if days else None, time.time()))
            break
        except sqlite3.IntegrityError:
            continue
    else:
        raise RuntimeError("could not generate a unique code")
    audit(conn, org_id, actor, "invite_created", f"max_uses={max_uses} days={days}")
    conn.commit()
    return code


def seats_used(conn, org_id: int) -> int:
    return conn.execute("SELECT COUNT(*) FROM org_members WHERE org_id=?", (org_id,)).fetchone()[0]


def join_org(conn, phone, code) -> dict:
    """Add the user to the organization behind an invite code.

    Returns {"ok": True, "org_id", "org_name"} or {"ok": False, "error": one of
    no_user | bad_code | expired | org_suspended | seats_full | other_org}.
    Joining the organization you are already in is a no-op success.
    """
    code = normalize_code(code)
    old_iso = conn.isolation_level
    conn.isolation_level = None          # manual transaction: seat check + insert atomically
    try:
        conn.execute("BEGIN IMMEDIATE")
        try:
            user = resolve_phone(conn, phone)
            if not user:
                result = {"ok": False, "error": "no_user"}
            else:
                result = _join_locked(conn, user, code)
            conn.execute("COMMIT" if result["ok"] else "ROLLBACK")
            return result
        except Exception:
            conn.execute("ROLLBACK")
            raise
    finally:
        conn.isolation_level = old_iso


def _join_locked(conn, user: str, code: str) -> dict:
    inv = conn.execute("SELECT org_id, max_uses, uses, expires_at, revoked_at FROM org_invites "
                       "WHERE code=?", (code,)).fetchone() if code else None
    if not inv or inv[4]:
        return {"ok": False, "error": "bad_code"}
    org_id, max_uses, uses, expires_at, _ = inv
    if (expires_at and expires_at < time.time()) or (max_uses is not None and uses >= max_uses):
        return {"ok": False, "error": "expired"}
    org = conn.execute("SELECT name, seat_limit, status FROM organizations WHERE id=?",
                       (org_id,)).fetchone()
    if not org or org[2] != "active":
        return {"ok": False, "error": "org_suspended"}
    name, seat_limit, _ = org
    current = conn.execute("SELECT org_id FROM org_members WHERE phone_number=?", (user,)).fetchone()
    if current:
        if current[0] == org_id:
            return {"ok": True, "org_id": org_id, "org_name": name, "already": True}
        return {"ok": False, "error": "other_org"}
    if seats_used(conn, org_id) >= seat_limit:
        return {"ok": False, "error": "seats_full"}
    conn.execute("INSERT INTO org_members (phone_number, org_id, joined_at) VALUES (?, ?, ?)",
                 (user, org_id, time.time()))
    conn.execute("UPDATE org_invites SET uses = uses + 1 WHERE code=?", (code,))
    audit(conn, org_id, f"app:{mask_phone(user)}", "member_joined", f"code={format_code(code)}")
    return {"ok": True, "org_id": org_id, "org_name": name}


def leave_org(conn, phone, actor: str | None = None) -> bool:
    user = resolve_phone(conn, phone) or _digits(phone)
    row = conn.execute("SELECT org_id FROM org_members WHERE phone_number=?", (user,)).fetchone()
    if not row:
        return False
    conn.execute("DELETE FROM org_members WHERE phone_number=?", (user,))
    audit(conn, row[0], actor or f"app:{mask_phone(user)}", "member_left")
    conn.commit()
    return True


def membership(conn, phone) -> dict | None:
    """{"org_id", "org_name", "role", "seat_active"} or None. seat_active is False
    when the organization is suspended (unpaid): the app then falls back to the
    normal personal subscription."""
    user = resolve_phone(conn, phone) or _digits(phone)
    row = conn.execute(
        "SELECT m.org_id, o.name, m.role, o.status FROM org_members m "
        "JOIN organizations o ON o.id = m.org_id WHERE m.phone_number=?", (user,)).fetchone()
    if not row:
        return None
    return {"org_id": row[0], "org_name": row[1], "role": row[2], "seat_active": row[3] == "active"}


def register_fields(conn, phone) -> dict:
    """Extra /register response fields. Older app builds ignore unknown keys."""
    m = membership(conn, phone)
    if not m:
        return {}
    return {"org": {"name": m["org_name"], "seat_active": m["seat_active"]}}


def forget_user(conn, phone: str) -> None:
    """Account deletion: drop membership and alert rows (caller commits)."""
    row = conn.execute("SELECT org_id FROM org_members WHERE phone_number=?", (phone,)).fetchone()
    conn.execute("DELETE FROM org_members WHERE phone_number=?", (phone,))
    conn.execute("DELETE FROM alerts WHERE phone_number=?", (phone,))
    if row:
        audit(conn, row[0], "system", "member_deleted_account", mask_phone(phone))


# ---------------------------------------------------------------------------
# Alerts
# ---------------------------------------------------------------------------

def record_alert(conn, user_phone, caller_number, source: str, scam_type: str,
                 confidence, reason=None, key_path: str = HMAC_KEY_PATH) -> int | None:
    """Store one scam alert. Text (reason) only for organization members whose
    organization has share_reason on. Also purges expired alert rows."""
    user = resolve_phone(conn, user_phone)
    if not user:
        return None
    org = conn.execute(
        "SELECT o.id, o.share_reason FROM org_members m JOIN organizations o ON o.id = m.org_id "
        "WHERE m.phone_number=?", (user,)).fetchone()
    org_id = org[0] if org else None
    if isinstance(reason, (list, tuple)):
        reason = "; ".join(str(r) for r in reason if r)
    keep_reason = bool(org and org[1] and reason)
    try:
        confidence = round(float(confidence), 3)
    except (TypeError, ValueError):
        confidence = None
    cur = conn.execute(
        "INSERT INTO alerts (phone_number, org_id, created_at, source, scam_type, confidence, "
        "reason, caller_masked, caller_hash) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
        (user, org_id, time.time(), (source or "")[:30], (scam_type or "UNKNOWN")[:40], confidence,
         str(reason)[:REASON_MAX_CHARS] if keep_reason else None,
         mask_phone(caller_number), caller_hash(caller_number, key_path)))
    purge_alerts(conn)
    conn.commit()
    return cur.lastrowid


def purge_alerts(conn) -> None:
    now = time.time()
    conn.execute("DELETE FROM alerts WHERE org_id IS NULL AND created_at < ?",
                 (now - CONSUMER_ALERT_DAYS * 86400,))
    conn.execute(
        "DELETE FROM alerts WHERE org_id IS NOT NULL AND created_at < ? - 86400 * COALESCE("
        "(SELECT alert_retention_days FROM organizations o WHERE o.id = alerts.org_id), ?)",
        (now, CONSUMER_ALERT_DAYS))


def apply_feedback(conn, phone, label: str, caller=None, scam_type=None) -> None:
    """The app's "Not a scam" / "It was a scam" buttons (/call-feedback).
    not_scam → the user's latest alert from the last 24 h becomes false_alarm.
    scam     → a 'missed' row (the user says a call we passed was a scam)."""
    user = resolve_phone(conn, phone)
    if not user:
        return
    now = time.time()
    if label == "not_scam":
        row = conn.execute("SELECT id FROM alerts WHERE phone_number=? AND created_at > ? "
                           "ORDER BY created_at DESC LIMIT 1", (user, now - 86400)).fetchone()
        if row:
            conn.execute("UPDATE alerts SET status='false_alarm', status_at=?, status_by='user' "
                         "WHERE id=?", (now, row[0]))
    elif label == "scam":
        org = conn.execute("SELECT org_id FROM org_members WHERE phone_number=?", (user,)).fetchone()
        conn.execute(
            "INSERT INTO alerts (phone_number, org_id, created_at, source, scam_type, status, "
            "status_at, status_by, caller_masked, caller_hash) "
            "VALUES (?, ?, ?, 'user_report', ?, 'missed', ?, 'user', ?, ?)",
            (user, org[0] if org else None, now, (scam_type or "UNKNOWN")[:40], now,
             mask_phone(caller), caller_hash(caller)))
    conn.commit()
