"""VocaGuard organization dashboard (step 2, 2026-12-14).

A separate service from token_server.py so a dashboard bug can never stop calls:
uvicorn listens on 127.0.0.1:8100 only, and token_server forwards requests for
Host dashboard.vocaguard.com to it (it owns port 443 and the TLS certificates).

Sign-in: email + a 6-digit code texted to the admin's phone (org_admins.phone).
Sessions: random token in an HttpOnly/Secure/SameSite=Strict cookie, only its
hash in the DB. Every state-changing request must carry the X-VG-Dash header
(a cross-site form can't set it). Members are shown masked; no call text except
the AI's short reason on alerts (org_store privacy rules).

Run locally:  VG_DB=/path/users.db VG_DASH_DEV=1 uvicorn app:app --port 8100
"""
import hashlib
import hmac
import os
import secrets
import sys
import threading
import time
from collections import Counter
from datetime import datetime, timedelta
from pathlib import Path
from zoneinfo import ZoneInfo

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import FileResponse, JSONResponse
from pydantic import BaseModel

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))           # org_store.py, sms_sender.py
import org_store  # noqa: E402

DB_PATH = os.environ.get("VG_DB", org_store.DB_PATH)
DEV = os.environ.get("VG_DASH_DEV") == "1"     # codes go to the log, cookie not Secure
# Demo instance (demo.vocaguard.com, own sample database reseeded nightly): one-click
# sign-in as the demo admin, no SMS, nothing is ever sent.
DEMO = os.environ.get("VG_DASH_DEMO") == "1"
STATIC_DIR = Path(os.environ.get("VG_DASH_STATIC", HERE / "static"))
TZ = ZoneInfo("Asia/Jerusalem")

COOKIE = "vg_dash"
SESSION_HOURS = 12
SESSION_IDLE_S = 4 * 3600
CODE_TTL_S = 600
CODE_MAX_ATTEMPTS = 5

app = FastAPI(title="VocaGuard Dashboard", docs_url=None, redoc_url=None, openapi_url=None)


def db():
    conn = org_store.connect(DB_PATH, timeout=10)
    return conn


with org_store.connect(DB_PATH) as _c:
    org_store.ensure_tables(_c)


# ---------------------------------------------------------------------------
# Rate limiting (in memory; one process)
# ---------------------------------------------------------------------------
_hits: dict[str, list[float]] = {}
_hits_lock = threading.Lock()


def rate_ok(key: str, limit: int, window_s: float) -> bool:
    now = time.time()
    with _hits_lock:
        recent = [t for t in _hits.get(key, []) if now - t < window_s]
        if len(recent) >= limit:
            _hits[key] = recent
            return False
        recent.append(now)
        _hits[key] = recent
        return True


def client_ip(request: Request) -> str:
    # token_server overwrites X-Forwarded-For with the real peer; we only listen on localhost.
    return request.headers.get("x-forwarded-for", "") or (request.client.host if request.client else "")


# ---------------------------------------------------------------------------
# Middleware: CSRF header + security headers
# ---------------------------------------------------------------------------
@app.middleware("http")
async def guard(request: Request, call_next):
    if request.url.path.startswith("/api/") and request.method not in ("GET", "HEAD"):
        if request.headers.get("x-vg-dash") != "1":
            return JSONResponse({"error": "forbidden"}, status_code=403)
    resp = await call_next(request)
    resp.headers["Content-Security-Policy"] = (
        "default-src 'self'; img-src 'self' data:; style-src 'self' 'unsafe-inline'; "
        "frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
    resp.headers["X-Content-Type-Options"] = "nosniff"
    resp.headers["Referrer-Policy"] = "no-referrer"
    resp.headers["X-Frame-Options"] = "DENY"
    if not DEV:
        resp.headers["Strict-Transport-Security"] = "max-age=31536000"
    if request.url.path.startswith("/api/"):
        resp.headers["Cache-Control"] = "no-store"
    return resp


# ---------------------------------------------------------------------------
# Sessions
# ---------------------------------------------------------------------------
def _h(token: str) -> str:
    return hashlib.sha256(token.encode()).hexdigest()


class Ctx:
    def __init__(self, admin_id, email, org_id, role, org_name):
        self.admin_id, self.email, self.org_id, self.role, self.org_name = \
            admin_id, email, org_id, role, org_name

    @property
    def actor(self):
        return f"admin:{self.email}"


def current(request: Request, write: bool = False) -> Ctx:
    token = request.cookies.get(COOKIE, "")
    if not token:
        raise HTTPException(401, "signed_out")
    now = time.time()
    conn = db()
    try:
        row = conn.execute(
            "SELECT s.admin_id, s.email, s.expires_at, s.last_seen_at, a.org_id, a.role, o.name, o.status "
            "FROM dash_sessions s JOIN org_admins a ON a.id = s.admin_id "
            "JOIN organizations o ON o.id = a.org_id WHERE s.token_hash=?", (_h(token),)).fetchone()
        if not row or row[2] < now or now - row[3] > SESSION_IDLE_S or row[1] != _admin_email(conn, row[0]):
            if row:
                conn.execute("DELETE FROM dash_sessions WHERE token_hash=?", (_h(token),))
                conn.commit()
            raise HTTPException(401, "signed_out")
        if now - row[3] > 60:
            conn.execute("UPDATE dash_sessions SET last_seen_at=? WHERE token_hash=?", (now, _h(token)))
            conn.commit()
    finally:
        conn.close()
    ctx = Ctx(row[0], row[1], row[4], row[5], row[6])
    if write and ctx.role != "admin":
        raise HTTPException(403, "read_only")
    return ctx


def _admin_email(conn, admin_id):
    r = conn.execute("SELECT email FROM org_admins WHERE id=?", (admin_id,)).fetchone()
    return r[0] if r else None


# ---------------------------------------------------------------------------
# Sign-in
# ---------------------------------------------------------------------------
class LoginStart(BaseModel):
    email: str


class LoginVerify(BaseModel):
    email: str
    code: str


def _send_code(phone: str, code: str):
    body = f"VocaGuard dashboard sign-in code: {code}\nValid for 10 minutes. Don't share it."
    if DEV:
        print(f"[dev] sign-in code for +{phone}: {code}", flush=True)
        return
    import sms_sender
    sms_sender.send("+" + phone, body)


@app.get("/api/config")
def config():
    return {"demo": DEMO}


if DEMO:
    from fastapi.responses import RedirectResponse as _Redirect

    @app.get("/api/demo/start")
    def demo_start(request: Request):
        """Sign in to the demo organization (sample data only) without a code."""
        if not rate_ok(f"demo-ip:{client_ip(request)}", 30, 3600):
            raise HTTPException(429, "rate_limited")
        conn = db()
        try:
            admin = conn.execute("SELECT id, email FROM org_admins WHERE role='admin' ORDER BY id LIMIT 1").fetchone()
            if not admin:
                raise HTTPException(503, "demo_not_ready")
            token, now = secrets.token_urlsafe(32), time.time()
            conn.execute("DELETE FROM dash_sessions WHERE expires_at < ?", (now,))
            conn.execute("INSERT INTO dash_sessions (token_hash, email, admin_id, created_at, expires_at, "
                         "last_seen_at, ip) VALUES (?, ?, ?, ?, ?, ?, ?)",
                         (_h(token), admin[1], admin[0], now, now + 4 * 3600, now, "demo"))
            conn.commit()
        finally:
            conn.close()
        r = _Redirect("/")
        r.set_cookie(COOKIE, token, max_age=4 * 3600, httponly=True, secure=not DEV, samesite="lax", path="/")
        return r


@app.post("/api/login/start")
def login_start(body: LoginStart, request: Request):
    if DEMO:
        raise HTTPException(403, "demo")
    email = body.email.strip().lower()[:200]
    ip = client_ip(request)
    if not rate_ok(f"start-ip:{ip}", 10, 900) or not rate_ok(f"start-email:{email}", 3, 900):
        raise HTTPException(429, "rate_limited")
    conn = db()
    try:
        row = conn.execute("SELECT phone FROM org_admins WHERE email=? AND phone IS NOT NULL "
                           "ORDER BY id LIMIT 1", (email,)).fetchone()
        if row:
            code = f"{secrets.randbelow(10**6):06d}"
            salt = secrets.token_hex(8)
            conn.execute("INSERT OR REPLACE INTO dash_login_codes (email, salt, code_hash, created_at, attempts) "
                         "VALUES (?, ?, ?, ?, 0)",
                         (email, salt, _h(salt + code), time.time()))
            conn.commit()
            try:
                _send_code(row[0], code)
            except Exception as e:
                print(f"login sms failed: {type(e).__name__}", flush=True)
                raise HTTPException(502, "sms_failed")
        # Same answer whether or not the email is known (no account probing).
        return {"sent": True, "phone_hint": "XX" + row[0][-2:] if row else "XX"}
    finally:
        conn.close()


@app.post("/api/login/verify")
def login_verify(body: LoginVerify, request: Request, response: Response):
    email = body.email.strip().lower()[:200]
    code = "".join(c for c in body.code if c.isdigit())
    ip = client_ip(request)
    if not rate_ok(f"verify-ip:{ip}", 20, 900):
        raise HTTPException(429, "rate_limited")
    conn = db()
    try:
        row = conn.execute("SELECT salt, code_hash, created_at, attempts FROM dash_login_codes WHERE email=?",
                           (email,)).fetchone()
        if not row or time.time() - row[2] > CODE_TTL_S or row[3] >= CODE_MAX_ATTEMPTS:
            raise HTTPException(401, "code_expired")
        if not hmac.compare_digest(_h(row[0] + code), row[1]):
            conn.execute("UPDATE dash_login_codes SET attempts = attempts + 1 WHERE email=?", (email,))
            conn.commit()
            raise HTTPException(401, "wrong_code")
        conn.execute("DELETE FROM dash_login_codes WHERE email=?", (email,))
        admin = conn.execute("SELECT id, org_id FROM org_admins WHERE email=? ORDER BY id LIMIT 1",
                             (email,)).fetchone()
        if not admin:
            raise HTTPException(401, "code_expired")
        token = secrets.token_urlsafe(32)
        now = time.time()
        conn.execute("DELETE FROM dash_sessions WHERE expires_at < ?", (now,))
        conn.execute("INSERT INTO dash_sessions (token_hash, email, admin_id, created_at, expires_at, "
                     "last_seen_at, ip) VALUES (?, ?, ?, ?, ?, ?, ?)",
                     (_h(token), email, admin[0], now, now + SESSION_HOURS * 3600, now, ip[:64]))
        conn.execute("UPDATE org_admins SET last_login_at=? WHERE email=?", (now, email))
        org_store.audit(conn, admin[1], f"admin:{email}", "admin_login", f"ip={ip[:64]}")
        conn.commit()
    finally:
        conn.close()
    response.set_cookie(COOKIE, token, max_age=SESSION_HOURS * 3600, httponly=True,
                        secure=not DEV, samesite="strict", path="/")
    return {"ok": True}


@app.post("/api/logout")
def logout(request: Request, response: Response):
    token = request.cookies.get(COOKIE, "")
    if token:
        conn = db()
        try:
            conn.execute("DELETE FROM dash_sessions WHERE token_hash=?", (_h(token),))
            conn.commit()
        finally:
            conn.close()
    response.delete_cookie(COOKIE, path="/")
    return {"ok": True}


@app.get("/api/me")
def me(request: Request):
    ctx = current(request)
    conn = db()
    try:
        orgs = [{"admin_id": a, "org_id": o, "name": n} for a, o, n in conn.execute(
            "SELECT a.id, o.id, o.name FROM org_admins a JOIN organizations o ON o.id = a.org_id "
            "WHERE a.email=? ORDER BY o.name", (ctx.email,))]
        org = conn.execute("SELECT name, seat_limit, plan, status, share_reason, alert_retention_days "
                           "FROM organizations WHERE id=?", (ctx.org_id,)).fetchone()
    finally:
        conn.close()
    return {"email": ctx.email, "role": ctx.role, "orgs": orgs, "demo": DEMO,
            "org": {"id": ctx.org_id, "name": org[0], "seat_limit": org[1], "plan": org[2],
                    "status": org[3], "share_reason": bool(org[4]), "retention_days": org[5]}}


class Switch(BaseModel):
    admin_id: int


@app.post("/api/switch-org")
def switch_org(body: Switch, request: Request):
    ctx = current(request)
    conn = db()
    try:
        if not conn.execute("SELECT 1 FROM org_admins WHERE id=? AND email=?",
                            (body.admin_id, ctx.email)).fetchone():
            raise HTTPException(404, "not_found")
        conn.execute("UPDATE dash_sessions SET admin_id=? WHERE token_hash=?",
                     (body.admin_id, _h(request.cookies.get(COOKIE, ""))))
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


# ---------------------------------------------------------------------------
# Data
# ---------------------------------------------------------------------------
def _member_rows(conn, org_id):
    """rowid, phone, label, joined_at for the organization's members."""
    return conn.execute("SELECT rowid, phone_number, label, joined_at FROM org_members WHERE org_id=? "
                        "ORDER BY COALESCE(label, phone_number)", (org_id,)).fetchall()


def _member_name(label, phone):
    return label or org_store.mask_phone(phone)


def _source_kind(source):
    s = source or ""
    if s.startswith("llm"):
        return "ai"
    if s.startswith("user"):
        return "user"
    return "keywords"


def _protection(conn, phone, now):
    """(status, last_call_at, last_seen). Status: protected | no_recent_calls | app_removed."""
    u = conn.execute("SELECT uninstalled_at, token_dead_at, last_seen FROM users WHERE phone_number=?",
                     (phone,)).fetchone()
    last_call = conn.execute("SELECT MAX(pushed_at) FROM call_events WHERE phone_number=?",
                             (phone,)).fetchone()[0] if _has_table(conn, "call_events") else None
    if not u or u[0] or u[1]:
        return "app_removed", last_call, u[2] if u else None
    if not last_call or now - last_call > 7 * 86400:
        return "no_recent_calls", last_call, u[2]
    return "protected", last_call, u[2]


_tables_cache: dict[str, bool] = {}


def _has_table(conn, name):
    if name not in _tables_cache:
        _tables_cache[name] = bool(conn.execute(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=?", (name,)).fetchone())
    return _tables_cache[name]


@app.get("/api/overview")
def overview(request: Request, days: int = 30):
    ctx = current(request)
    days = max(1, min(days, 365))
    now = time.time()
    since = now - days * 86400
    conn = db()
    try:
        members = _member_rows(conn, ctx.org_id)
        phones = [m[1] for m in members]
        seat_limit = conn.execute("SELECT seat_limit FROM organizations WHERE id=?",
                                  (ctx.org_id,)).fetchone()[0]
        calls = 0
        if phones and _has_table(conn, "call_events"):
            q = ",".join("?" * len(phones))
            calls = conn.execute(f"SELECT COUNT(*) FROM call_events WHERE phone_number IN ({q}) "
                                 f"AND pushed_at > ? AND accepted_at IS NOT NULL",
                                 (*phones, since)).fetchone()[0]
        alerts = conn.execute("SELECT created_at, scam_type, status FROM alerts WHERE org_id=? "
                              "AND created_at > ?", (ctx.org_id, since)).fetchall()
        attention = []
        for rid, phone, label, _ in members:
            status, last_call, _seen = _protection(conn, phone, now)
            if status != "protected":
                attention.append({"id": rid, "name": _member_name(label, phone), "status": status,
                                  "last_call_at": last_call})
    finally:
        conn.close()
    by_status = Counter(a[2] for a in alerts)
    by_type = Counter(a[1] for a in alerts if a[2] != "false_alarm")
    today = datetime.now(TZ).date()
    per_day = Counter(datetime.fromtimestamp(a[0], TZ).date() for a in alerts if a[2] != "false_alarm")
    series = [{"date": (today - timedelta(days=i)).isoformat(),
               "alerts": per_day.get(today - timedelta(days=i), 0)} for i in range(days - 1, -1, -1)]
    return {
        "days": days,
        "seats": {"used": len(members), "limit": seat_limit},
        "calls_checked": calls,
        "alerts": {"total": sum(v for k, v in by_status.items() if k != "false_alarm"),
                   "open": by_status.get("open", 0), "handled": by_status.get("handled", 0),
                   "false_alarm": by_status.get("false_alarm", 0), "missed": by_status.get("missed", 0)},
        "by_type": [{"type": t, "count": c} for t, c in by_type.most_common()],
        "series": series,
        "attention": attention,
    }


@app.get("/api/alerts")
def alerts(request: Request, status: str = "", days: int = 90, limit: int = 50, offset: int = 0):
    ctx = current(request)
    days, limit, offset = max(1, min(days, 365)), max(1, min(limit, 200)), max(0, offset)
    where, args = "a.org_id=? AND a.created_at > ?", [ctx.org_id, time.time() - days * 86400]
    if status in org_store.ALERT_STATUSES:
        where += " AND a.status=?"
        args.append(status)
    conn = db()
    try:
        total = conn.execute(f"SELECT COUNT(*) FROM alerts a WHERE {where}", args).fetchone()[0]
        rows = conn.execute(
            f"SELECT a.id, a.created_at, a.phone_number, m.label, a.source, a.scam_type, a.confidence, "
            f"a.reason, a.caller_masked, a.caller_hash, a.status, a.status_at, a.status_by "
            f"FROM alerts a LEFT JOIN org_members m ON m.phone_number = a.phone_number "
            f"WHERE {where} ORDER BY a.created_at DESC LIMIT ? OFFSET ?", (*args, limit, offset)).fetchall()
        hashes = {r[9] for r in rows if r[9]}
        repeats = {}
        if hashes:
            q = ",".join("?" * len(hashes))
            repeats = dict(conn.execute(
                f"SELECT caller_hash, COUNT(*) FROM alerts WHERE org_id=? AND caller_hash IN ({q}) "
                f"GROUP BY caller_hash", (ctx.org_id, *hashes)).fetchall())
    finally:
        conn.close()
    return {"total": total, "items": [{
        "id": r[0], "created_at": r[1], "member": _member_name(r[3], r[2]), "source": _source_kind(r[4]),
        "scam_type": r[5], "confidence": r[6], "reason": r[7], "caller": r[8],
        "caller_alerts": repeats.get(r[9], 1) if r[9] else 1,
        "status": r[10], "status_at": r[11], "status_by": r[12]} for r in rows]}


class AlertStatus(BaseModel):
    status: str


@app.post("/api/alerts/{alert_id}/status")
def set_alert_status(alert_id: int, body: AlertStatus, request: Request):
    ctx = current(request, write=True)
    if body.status not in ("open", "handled", "false_alarm"):
        raise HTTPException(400, "bad_status")
    conn = db()
    try:
        cur = conn.execute("UPDATE alerts SET status=?, status_at=?, status_by=? WHERE id=? AND org_id=?",
                           (body.status, time.time(), ctx.actor, alert_id, ctx.org_id))
        if not cur.rowcount:
            raise HTTPException(404, "not_found")
        org_store.audit(conn, ctx.org_id, ctx.actor, "alert_status", f"alert={alert_id} -> {body.status}")
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


@app.get("/api/members")
def members(request: Request):
    ctx = current(request)
    now = time.time()
    conn = db()
    try:
        out = []
        for rid, phone, label, joined in _member_rows(conn, ctx.org_id):
            status, last_call, seen = _protection(conn, phone, now)
            n = conn.execute("SELECT COUNT(*) FROM alerts WHERE org_id=? AND phone_number=? "
                             "AND created_at > ? AND status != 'false_alarm'",
                             (ctx.org_id, phone, now - 30 * 86400)).fetchone()[0]
            out.append({"id": rid, "label": label, "phone": org_store.mask_phone(phone), "joined_at": joined,
                        "status": status, "last_call_at": last_call, "last_seen": seen, "alerts_30d": n})
        invites = [{"code": org_store.format_code(c), "uses": u, "max_uses": mx, "expires_at": e,
                    "valid": not r and not (e and e < now) and not (mx is not None and u >= mx)}
                   for c, u, mx, e, r in conn.execute(
                       "SELECT code, uses, max_uses, expires_at, revoked_at FROM org_invites "
                       "WHERE org_id=? AND revoked_at IS NULL ORDER BY created_at DESC", (ctx.org_id,))]
        seat_limit = conn.execute("SELECT seat_limit FROM organizations WHERE id=?",
                                  (ctx.org_id,)).fetchone()[0]
    finally:
        conn.close()
    return {"members": out, "invites": invites, "seats": {"used": len(out), "limit": seat_limit}}


class MemberLabel(BaseModel):
    label: str


def _member_phone(conn, org_id, member_id):
    r = conn.execute("SELECT phone_number FROM org_members WHERE rowid=? AND org_id=?",
                     (member_id, org_id)).fetchone()
    if not r:
        raise HTTPException(404, "not_found")
    return r[0]


@app.post("/api/members/{member_id}/label")
def label_member(member_id: int, body: MemberLabel, request: Request):
    ctx = current(request, write=True)
    label = " ".join(body.label.split())[:60] or None
    conn = db()
    try:
        phone = _member_phone(conn, ctx.org_id, member_id)
        conn.execute("UPDATE org_members SET label=? WHERE phone_number=?", (label, phone))
        org_store.audit(conn, ctx.org_id, ctx.actor, "member_renamed", f"{org_store.mask_phone(phone)} -> {label}")
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


@app.post("/api/members/{member_id}/remove")
def remove_member(member_id: int, request: Request):
    ctx = current(request, write=True)
    conn = db()
    try:
        phone = _member_phone(conn, ctx.org_id, member_id)
    finally:
        conn.close()
    conn = db()
    try:
        org_store.leave_org(conn, phone, actor=ctx.actor)
    finally:
        conn.close()
    return {"ok": True}


class NewInvite(BaseModel):
    max_uses: int | None = None
    days: float | None = 30


@app.post("/api/invites")
def new_invite(body: NewInvite, request: Request):
    ctx = current(request, write=True)
    max_uses = body.max_uses if body.max_uses and body.max_uses > 0 else None
    days = body.days if body.days and body.days > 0 else None
    conn = db()
    try:
        code = org_store.create_invite(conn, ctx.org_id, max_uses, days, actor=ctx.actor)
    finally:
        conn.close()
    return {"code": org_store.format_code(code)}


@app.post("/api/invites/{code}/revoke")
def revoke_invite(code: str, request: Request):
    ctx = current(request, write=True)
    code = org_store.normalize_code(code)
    conn = db()
    try:
        cur = conn.execute("UPDATE org_invites SET revoked_at=? WHERE code=? AND org_id=?",
                           (time.time(), code, ctx.org_id))
        if not cur.rowcount:
            raise HTTPException(404, "not_found")
        org_store.audit(conn, ctx.org_id, ctx.actor, "invite_revoked", org_store.format_code(code))
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


# ---------------------------------------------------------------------------
# Notifications (step 3): who gets alerts, filters, test messages, history.
# notifier.py does the sending.
# ---------------------------------------------------------------------------
import re  # noqa: E402

NOTIFY_LIMITS = {"sms": 5, "email": 10, "webhook": 3}
EMAIL_RE = re.compile(r"^[^@\s]{1,64}@[^@\s]{1,255}\.[a-zA-Z]{2,}$")
SMTP_CONFIG = os.environ.get("VG_SMTP_CONFIG", "/opt/vocaguard/smtp.json")


def email_available() -> bool:
    try:
        return os.path.getsize(SMTP_CONFIG) > 0
    except OSError:
        return False


def _clean_target(kind: str, target: str) -> str:
    target = (target or "").strip()
    if kind == "sms":
        d = "".join(c for c in target if c.isdigit())
        if d.startswith("0"):
            d = "972" + d[1:]
        if not 10 <= len(d) <= 15:
            raise HTTPException(400, "bad_phone")
        return d
    if kind == "email":
        if not EMAIL_RE.match(target) or len(target) > 254:
            raise HTTPException(400, "bad_email")
        return target.lower()
    if kind == "webhook":
        from urllib.parse import urlsplit
        u = urlsplit(target)
        if u.scheme != "https" or not u.hostname or len(target) > 500:
            raise HTTPException(400, "bad_url")
        try:
            import ipaddress
            if not ipaddress.ip_address(u.hostname).is_global:
                raise HTTPException(400, "bad_url")
        except ValueError:
            if u.hostname == "localhost" or u.hostname.endswith((".local", ".internal", ".localhost")):
                raise HTTPException(400, "bad_url")
        return target
    raise HTTPException(400, "bad_kind")


def _clean_types(types):
    if not types:
        return None
    bad = [t for t in types if t not in org_store.SCAM_TYPES]
    if bad:
        raise HTTPException(400, "bad_type")
    return ",".join(sorted(set(types)))


def _show_target(kind, target):
    return "+" + target if kind == "sms" else target


class NewRecipient(BaseModel):
    kind: str
    target: str
    label: str | None = None
    types: list[str] | None = None
    min_confidence: float = 0
    include_missed: bool = True


class EditRecipient(BaseModel):
    label: str | None = None
    enabled: bool | None = None
    types: list[str] | None = None
    min_confidence: float | None = None
    include_missed: bool | None = None


class Settings(BaseModel):
    language: str


@app.get("/api/notify")
def notify_list(request: Request):
    ctx = current(request)
    conn = db()
    try:
        rows = conn.execute("SELECT id, kind, target, label, enabled, types, min_confidence, include_missed, "
                            "secret, last_status, last_at FROM org_notify WHERE org_id=? ORDER BY id",
                            (ctx.org_id,)).fetchall()
        lang = conn.execute("SELECT language FROM organizations WHERE id=?", (ctx.org_id,)).fetchone()[0]
    finally:
        conn.close()
    return {
        "language": lang, "email_available": email_available() or DEMO, "scam_types": list(org_store.SCAM_TYPES),
        "limits": NOTIFY_LIMITS,
        "recipients": [{
            "id": r[0], "kind": r[1], "target": _show_target(r[1], r[2]), "label": r[3], "enabled": bool(r[4]),
            "types": r[5].split(",") if r[5] else [], "min_confidence": r[6], "include_missed": bool(r[7]),
            "secret": r[8] if ctx.role == "admin" else None, "last_status": r[9], "last_at": r[10]}
            for r in rows]}


@app.post("/api/notify")
def notify_add(body: NewRecipient, request: Request):
    ctx = current(request, write=True)
    target = _clean_target(body.kind, body.target)
    if body.kind == "email" and not (email_available() or DEMO):
        raise HTTPException(400, "email_unavailable")
    if not 0 <= body.min_confidence <= 1:
        raise HTTPException(400, "bad_confidence")
    conn = db()
    try:
        n = conn.execute("SELECT COUNT(*) FROM org_notify WHERE org_id=? AND kind=?",
                         (ctx.org_id, body.kind)).fetchone()[0]
        if n >= NOTIFY_LIMITS[body.kind]:
            raise HTTPException(409, "too_many")
        if conn.execute("SELECT 1 FROM org_notify WHERE org_id=? AND kind=? AND target=?",
                        (ctx.org_id, body.kind, target)).fetchone():
            raise HTTPException(409, "exists")
        secret = "whsec_" + secrets.token_urlsafe(24) if body.kind == "webhook" else None
        cur = conn.execute(
            "INSERT INTO org_notify (org_id, kind, target, label, types, min_confidence, include_missed, "
            "secret, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
            (ctx.org_id, body.kind, target, (body.label or "").strip()[:60] or None, _clean_types(body.types),
             body.min_confidence, int(body.include_missed), secret, time.time()))
        org_store.audit(conn, ctx.org_id, ctx.actor, "recipient_added", f"{body.kind} {_show_target(body.kind, target)}")
        conn.commit()
    finally:
        conn.close()
    return {"id": cur.lastrowid, "secret": secret}


def _recipient(conn, org_id, rid):
    r = conn.execute("SELECT kind, target FROM org_notify WHERE id=? AND org_id=?", (rid, org_id)).fetchone()
    if not r:
        raise HTTPException(404, "not_found")
    return r


@app.post("/api/notify/{rid}/update")
def notify_update(rid: int, body: EditRecipient, request: Request):
    ctx = current(request, write=True)
    sets, args = [], []
    if body.label is not None:
        sets.append("label=?"); args.append(body.label.strip()[:60] or None)
    if body.enabled is not None:
        sets.append("enabled=?"); args.append(int(body.enabled))
    if body.types is not None:
        sets.append("types=?"); args.append(_clean_types(body.types))
    if body.min_confidence is not None:
        if not 0 <= body.min_confidence <= 1:
            raise HTTPException(400, "bad_confidence")
        sets.append("min_confidence=?"); args.append(body.min_confidence)
    if body.include_missed is not None:
        sets.append("include_missed=?"); args.append(int(body.include_missed))
    if not sets:
        return {"ok": True}
    conn = db()
    try:
        kind, target = _recipient(conn, ctx.org_id, rid)
        conn.execute(f"UPDATE org_notify SET {', '.join(sets)} WHERE id=?", (*args, rid))
        org_store.audit(conn, ctx.org_id, ctx.actor, "recipient_changed",
                        f"{kind} {_show_target(kind, target)}: " + ", ".join(x.split("=")[0] for x in sets))
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


@app.post("/api/notify/{rid}/delete")
def notify_delete(rid: int, request: Request):
    ctx = current(request, write=True)
    conn = db()
    try:
        kind, target = _recipient(conn, ctx.org_id, rid)
        conn.execute("DELETE FROM org_notify WHERE id=?", (rid,))
        conn.execute("UPDATE notify_deliveries SET status='failed', error='recipient removed' "
                     "WHERE notify_id=? AND status='pending'", (rid,))
        org_store.audit(conn, ctx.org_id, ctx.actor, "recipient_removed", f"{kind} {_show_target(kind, target)}")
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


@app.post("/api/notify/{rid}/test")
def notify_test(rid: int, request: Request):
    ctx = current(request, write=True)
    if not rate_ok(f"notify-test:{ctx.org_id}", 5, 600):
        raise HTTPException(429, "rate_limited")
    conn = db()
    try:
        kind, target = _recipient(conn, ctx.org_id, rid)
        now = time.time()
        if DEMO:   # no notifier runs for the demo: show it as delivered, send nothing
            conn.execute("INSERT INTO notify_deliveries (alert_id, notify_id, org_id, status, attempts, next_at, "
                         "created_at, sent_at) VALUES (NULL, ?, ?, 'sent', 1, ?, ?, ?)",
                         (rid, ctx.org_id, now, now, now))
            conn.execute("UPDATE org_notify SET last_status='ok', last_at=? WHERE id=?", (now, rid))
        else:
            conn.execute("INSERT INTO notify_deliveries (alert_id, notify_id, org_id, next_at, created_at) "
                         "VALUES (NULL, ?, ?, ?, ?)", (rid, ctx.org_id, now, now))
        org_store.audit(conn, ctx.org_id, ctx.actor, "recipient_tested", f"{kind} {_show_target(kind, target)}")
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


@app.post("/api/notify/{rid}/rotate-secret")
def notify_rotate(rid: int, request: Request):
    ctx = current(request, write=True)
    conn = db()
    try:
        kind, target = _recipient(conn, ctx.org_id, rid)
        if kind != "webhook":
            raise HTTPException(400, "not_webhook")
        secret = "whsec_" + secrets.token_urlsafe(24)
        conn.execute("UPDATE org_notify SET secret=? WHERE id=?", (secret, rid))
        org_store.audit(conn, ctx.org_id, ctx.actor, "webhook_secret_rotated", target)
        conn.commit()
    finally:
        conn.close()
    return {"secret": secret}


@app.get("/api/notify/deliveries")
def notify_deliveries(request: Request, limit: int = 50):
    ctx = current(request)
    conn = db()
    try:
        rows = conn.execute(
            "SELECT d.id, d.alert_id, d.status, d.attempts, d.created_at, d.sent_at, d.error, n.kind, n.target, "
            "n.label FROM notify_deliveries d LEFT JOIN org_notify n ON n.id = d.notify_id "
            "WHERE d.org_id=? ORDER BY d.id DESC LIMIT ?", (ctx.org_id, max(1, min(limit, 200)))).fetchall()
    finally:
        conn.close()
    return {"items": [{
        "id": r[0], "alert_id": r[1], "test": r[1] is None, "status": r[2], "attempts": r[3], "created_at": r[4],
        "sent_at": r[5], "error": r[6], "kind": r[7],
        "recipient": (r[9] or _show_target(r[7], r[8])) if r[7] else None} for r in rows]}


@app.post("/api/settings")
def settings(body: Settings, request: Request):
    ctx = current(request, write=True)
    if body.language not in ("he", "en"):
        raise HTTPException(400, "bad_language")
    conn = db()
    try:
        conn.execute("UPDATE organizations SET language=? WHERE id=?", (body.language, ctx.org_id))
        org_store.audit(conn, ctx.org_id, ctx.actor, "language_changed", body.language)
        conn.commit()
    finally:
        conn.close()
    return {"ok": True}


# ---------------------------------------------------------------------------
# Reports (step 5): monthly summary (printable) + CSV export of alerts.
# ---------------------------------------------------------------------------
import csv  # noqa: E402
import io  # noqa: E402


def _month_bounds(month: str):
    """'YYYY-MM' (Israel time) -> (start_epoch, end_epoch, previous 'YYYY-MM')."""
    try:
        y, m = (int(x) for x in month.split("-"))
        start = datetime(y, m, 1, tzinfo=TZ)
    except (ValueError, TypeError):
        raise HTTPException(400, "bad_month")
    end = datetime(y + (m == 12), m % 12 + 1, 1, tzinfo=TZ)
    prev = datetime(y - (m == 1), (m - 2) % 12 + 1, 1, tzinfo=TZ)
    return start.timestamp(), end.timestamp(), prev.strftime("%Y-%m")


def _period_counts(conn, org_id, phones, start, end):
    calls = 0
    if phones and _has_table(conn, "call_events"):
        q = ",".join("?" * len(phones))
        calls = conn.execute(f"SELECT COUNT(*) FROM call_events WHERE phone_number IN ({q}) "
                             f"AND pushed_at >= ? AND pushed_at < ? AND accepted_at IS NOT NULL",
                             (*phones, start, end)).fetchone()[0]
    alerts = conn.execute("SELECT COUNT(*) FROM alerts WHERE org_id=? AND created_at >= ? AND created_at < ? "
                          "AND status NOT IN ('false_alarm', 'missed')", (org_id, start, end)).fetchone()[0]
    return calls, alerts


@app.get("/api/report")
def report(request: Request, month: str = ""):
    ctx = current(request)
    month = month or datetime.now(TZ).strftime("%Y-%m")
    start, end, prev_month = _month_bounds(month)
    pstart, pend, _ = _month_bounds(prev_month)
    now = time.time()
    conn = db()
    try:
        org = conn.execute("SELECT name, seat_limit, created_at FROM organizations WHERE id=?",
                           (ctx.org_id,)).fetchone()
        members = _member_rows(conn, ctx.org_id)
        phones = [m[1] for m in members]
        names = {m[1]: _member_name(m[2], m[1]) for m in members}
        calls, alerts_n = _period_counts(conn, ctx.org_id, phones, start, end)
        prev_calls, prev_alerts = _period_counts(conn, ctx.org_id, phones, pstart, pend)
        rows = conn.execute("SELECT created_at, phone_number, scam_type, status, caller_masked, caller_hash, source "
                            "FROM alerts WHERE org_id=? AND created_at >= ? AND created_at < ?",
                            (ctx.org_id, start, end)).fetchall()
        sent = conn.execute("SELECT COUNT(*) FROM notify_deliveries WHERE org_id=? AND alert_id IS NOT NULL "
                            "AND status='sent' AND sent_at >= ? AND sent_at < ?",
                            (ctx.org_id, start, end)).fetchone()[0]
        attention = []
        for rid, phone, label, _ in members:
            status, last_call, _seen = _protection(conn, phone, now)
            if status != "protected":
                attention.append({"name": _member_name(label, phone), "status": status, "last_call_at": last_call})
    finally:
        conn.close()
    real = [r for r in rows if r[3] not in ("false_alarm", "missed")]
    by_status = Counter(r[3] for r in rows)
    by_member = Counter(names.get(r[1], org_store.mask_phone(r[1])) for r in real)
    callers: dict[str, dict] = {}
    for r in real:
        if r[5]:
            c = callers.setdefault(r[5], {"caller": r[4], "alerts": 0, "members": set()})
            c["alerts"] += 1
            c["members"].add(r[1])
    repeat = sorted(({"caller": c["caller"], "alerts": c["alerts"], "members": len(c["members"])}
                     for c in callers.values() if c["alerts"] > 1), key=lambda x: -x["alerts"])[:10]
    weekly = Counter(int((r[0] - start) // (7 * 86400)) for r in real)
    partial = end > now          # the current month: so far, no comparison with a full month
    weeks = max(1, int((min(end, now) - start + 7 * 86400 - 1) // (7 * 86400)))
    return {
        "organization": org[0], "month": month, "start": start, "end": end, "generated_at": now,
        "partial": partial,
        "seats": {"used": len(members), "limit": org[1]},
        "calls_checked": calls, "alerts": alerts_n,
        "previous": {"month": prev_month, "calls_checked": prev_calls, "alerts": prev_alerts},
        "status": {"handled": by_status.get("handled", 0), "open": by_status.get("open", 0),
                   "false_alarm": by_status.get("false_alarm", 0), "missed": by_status.get("missed", 0)},
        "by_type": [{"type": t, "count": c} for t, c in Counter(r[2] for r in real).most_common()],
        "by_source": dict(Counter(_source_kind(r[6]) for r in real)),
        "top_members": [{"name": n, "alerts": c} for n, c in by_member.most_common(10)],
        "repeat_callers": repeat,
        "weekly": [weekly.get(i, 0) for i in range(weeks)],
        "notifications_sent": sent,
        "attention": attention,
    }


@app.get("/api/alerts.csv")
def alerts_csv(request: Request, month: str = "", days: int = 90):
    ctx = current(request)
    if month:
        start, end, _ = _month_bounds(month)
    else:
        end = time.time() + 1
        start = end - max(1, min(days, 365)) * 86400
    conn = db()
    try:
        rows = conn.execute(
            "SELECT a.id, a.created_at, a.phone_number, m.label, a.scam_type, a.confidence, a.source, a.status, "
            "a.caller_masked, a.reason, a.status_by FROM alerts a LEFT JOIN org_members m "
            "ON m.phone_number = a.phone_number WHERE a.org_id=? AND a.created_at >= ? AND a.created_at < ? "
            "ORDER BY a.created_at", (ctx.org_id, start, end)).fetchall()
        org_store.audit(conn, ctx.org_id, ctx.actor, "alerts_exported", f"{month or f'{days} days'}: {len(rows)} rows")
        conn.commit()
    finally:
        conn.close()
    buf = io.StringIO()
    buf.write("\ufeff")   # BOM: Excel opens Hebrew text correctly
    w = csv.writer(buf)
    w.writerow(["id", "time", "member", "phone", "scam_type", "confidence", "detected_by", "status",
                "caller", "reason", "status_by"])
    def cell(v):
        """No spreadsheet formulas from typed names or call text (CSV injection)."""
        v = "" if v is None else str(v)
        return "'" + v if v[:1] in ("=", "+", "-", "@", chr(9), chr(13)) else v

    for r in rows:
        w.writerow([r[0], datetime.fromtimestamp(r[1], TZ).strftime("%Y-%m-%d %H:%M"), cell(r[3]),
                    org_store.mask_phone(r[2]), cell(r[4]), "" if r[5] is None else round(r[5], 2),
                    _source_kind(r[6]), r[7], cell(r[8]), cell(r[9]), cell(r[10])])
    name = f"vocaguard-alerts-{month or 'last-' + str(days) + '-days'}.csv"
    return Response(buf.getvalue().encode("utf-8"), media_type="text/csv; charset=utf-8",
                    headers={"Content-Disposition": f'attachment; filename="{name}"'})


@app.get("/api/activity")
def activity(request: Request, limit: int = 100):
    ctx = current(request)
    conn = db()
    try:
        rows = conn.execute("SELECT created_at, actor, action, detail FROM audit_log WHERE org_id=? "
                            "ORDER BY id DESC LIMIT ?", (ctx.org_id, max(1, min(limit, 500)))).fetchall()
    finally:
        conn.close()
    return {"items": [{"at": r[0], "actor": r[1], "action": r[2], "detail": r[3]} for r in rows]}


if DEV:
    from fastapi.responses import RedirectResponse

    @app.get("/api/dev/login")
    def dev_login(email: str, next: str = "/"):
        """Local development only (VG_DASH_DEV=1): sign in without SMS, for screenshots."""
        conn = db()
        try:
            admin = conn.execute("SELECT id FROM org_admins WHERE email=? ORDER BY id LIMIT 1",
                                 (email,)).fetchone()
            if not admin:
                raise HTTPException(404, "not_found")
            token, now = secrets.token_urlsafe(32), time.time()
            conn.execute("INSERT INTO dash_sessions (token_hash, email, admin_id, created_at, expires_at, "
                         "last_seen_at, ip) VALUES (?, ?, ?, ?, ?, ?, 'dev')",
                         (_h(token), email, admin[0], now, now + 3600, now))
            conn.commit()
        finally:
            conn.close()
        r = RedirectResponse(next if next.startswith("/") else "/")
        r.set_cookie(COOKIE, token, httponly=True, samesite="lax", path="/")
        return r


@app.get("/healthz")
def healthz():
    return {"ok": True}


# ---------------------------------------------------------------------------
# Frontend (built React app)
# ---------------------------------------------------------------------------
@app.get("/{path:path}")
def spa(path: str):
    if path.startswith("api/"):
        raise HTTPException(404, "not_found")
    f = (STATIC_DIR / path).resolve()
    if path and f.is_file() and STATIC_DIR.resolve() in f.parents:
        headers = {"Cache-Control": "public, max-age=31536000, immutable"} if path.startswith("assets/") else {}
        return FileResponse(f, headers=headers)
    index = STATIC_DIR / "index.html"
    if not index.is_file():
        return JSONResponse({"error": "frontend not built"}, status_code=503)
    return FileResponse(index, headers={"Cache-Control": "no-cache"})
