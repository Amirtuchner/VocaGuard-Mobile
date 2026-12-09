#!/opt/vocaguard-venv/bin/python3
"""Daily DID-pool maintenance (run by vocaguard-did-maintenance.timer).

1. Dead-token check: FCM dry-run to every user's token. UNREGISTERED → token_dead_at.
   A token that died since the last run also gets the one-time "cancel forwarding"
   SMS with the leave-survey link (leave_survey.py), marked by uninstalled_at, which
   the call-time SMS in notify_incoming.py checks too. Capped per run.
2. Reclaim: a dedicated DID whose owner has been gone (uninstalled_at / token_dead_at)
   for RECLAIM_DAYS goes back to the pool. token_server only re-assigns it after
   DID_QUARANTINE_DAYS with no forwarded calls, so stale *21* can't ring a new owner.
3. Low-pool alert: SMS the admin when assignable DIDs < LOW_POOL_THRESHOLD, or when
   users who need a dedicated DID are stuck without one.

Usage: did_maintenance.py [--dry-run]   (--dry-run: report only, change nothing, no SMS)
"""
import sys, time, sqlite3, logging

DB_PATH             = "/opt/vocaguard/data/users.db"   # root:asterisk 0660 in a 2770 dir so AGI helpers (asterisk user) can write
SERVICE_ACCOUNT     = "/opt/vocaguard/service-account.json"
ADMIN_PHONE_FILE    = "/opt/vocaguard/admin_phone.txt"   # E.164, e.g. +9725XXXXXXXX
LOG_FILE            = "/var/log/vocaguard_did_maintenance.log"
RECLAIM_DAYS        = 14
DID_QUARANTINE_DAYS = 30   # keep in sync with token_server.DID_QUARANTINE_DAYS
LOW_POOL_THRESHOLD  = 5

DRY = "--dry-run" in sys.argv
logging.basicConfig(
    level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s",
    handlers=[logging.StreamHandler()] + ([] if DRY else [logging.FileHandler(LOG_FILE)]),
)
log = logging.getLogger("did_maint")


def check_dead_tokens(conn) -> tuple[int, int, list]:
    """Returns (dead, tokens_checked, newly_dead) — newly_dead = [(phone, token)]
    whose token died since the last run and who haven't had the uninstall SMS."""
    import firebase_admin
    from firebase_admin import credentials, messaging
    firebase_admin.initialize_app(credentials.Certificate(SERVICE_ACCOUNT))
    dead = 0
    newly = []
    rows = conn.execute("SELECT phone_number, fcm_token, token_dead_at, uninstalled_at "
                        "FROM users WHERE fcm_token != ''").fetchall()
    for phone, token, dead_at, uninstalled_at in rows:
        try:
            messaging.send(messaging.Message(data={"type": "ping"}, token=token), dry_run=True)
            if dead_at:  # alive again without re-registering (rare) → clear
                conn.execute("UPDATE users SET token_dead_at=NULL WHERE phone_number=?", (phone,))
        except messaging.UnregisteredError:
            dead += 1
            if not dead_at:
                log.info("token dead: %s", phone)
                conn.execute("UPDATE users SET token_dead_at=? WHERE phone_number=?", (time.time(), phone))
                if not uninstalled_at:
                    newly.append((phone, token))
        except Exception as e:
            log.warning("dry-run failed for %s: %s (left unchanged)", phone, e)
    return dead, len(rows), newly


# A burst of newly-dead tokens in one night is far more likely an FCM / service-
# account problem than a wave of uninstalls: text nobody, tell the admin instead.
MAX_UNINSTALL_SMS_PER_RUN = 5


def send_uninstall_sms(newly: list, checked: int):
    """Same one-time "forwarding may still be on, dial ##21#" SMS that
    notify_incoming.py sends at call time, plus the leave-survey link
    (leave_survey.py). Without this, someone who uninstalls and gets no forwarded
    call never hears from us. uninstalled_at marks it sent for both paths."""
    if not newly:
        return
    if len(newly) > MAX_UNINSTALL_SMS_PER_RUN or len(newly) > max(2, checked // 3):
        log.warning("%d tokens died since the last run (of %d) — suspicious, uninstall SMS skipped",
                    len(newly), checked)
        send_admin_sms(f"VocaGuard: {len(newly)} of {checked} app tokens went dead overnight. "
                       f"Uninstall SMS NOT sent - check FCM / service account first.")
        return
    import leave_survey
    from twilio.rest import Client
    sid      = open("/opt/vocaguard/twilio_sid.txt").read().strip()
    tok      = open("/opt/vocaguard/twilio_token.txt").read().strip()
    from_num = open("/opt/vocaguard/twilio_number.txt").read().strip()
    for phone, token in newly:
        try:
            conn = sqlite3.connect(DB_PATH, timeout=30)
            # Claim it: still the same dead token (no re-register since) and no SMS yet.
            cur = conn.execute("UPDATE users SET uninstalled_at=? WHERE phone_number=? "
                               "AND fcm_token=? AND uninstalled_at IS NULL",
                               (time.time(), phone, token))
            if cur.rowcount != 1:
                conn.close()
                continue
            link = leave_survey.new_link(conn, phone)
            conn.commit()
            conn.close()
            digits = "".join(c for c in phone if c.isdigit())
            if not digits.startswith("972"):
                log.info("uninstall SMS skipped for non-IL …%s", digits[-4:])
                continue
            m = Client(sid, tok).messages.create(to=f"+{digits}", from_=from_num,
                                                 body=leave_survey.sms_body(link))
            log.info("uninstall SMS sent to …%s survey=%s sid=%s", digits[-4:], bool(link), m.sid)
        except Exception as e:
            log.error("uninstall SMS failed for …%s: %s", phone[-4:], e)


def reclaim(conn) -> list:
    cutoff = time.time() - RECLAIM_DAYS * 86400
    rows = conn.execute(
        "SELECT u.phone_number, u.did_number FROM users u "
        "JOIN did_pool p ON p.did_number = u.did_number AND p.assigned_to = u.phone_number "
        "WHERE COALESCE(u.uninstalled_at, u.token_dead_at) < ?", (cutoff,)
    ).fetchall()
    for phone, did in rows:
        log.info("reclaim DID %s from %s (gone > %dd)", did, phone, RECLAIM_DAYS)
        conn.execute("UPDATE did_pool SET assigned_to=NULL, released_at=? WHERE did_number=?",
                     (time.time(), did))
        conn.execute("UPDATE users SET did_number=NULL WHERE phone_number=?", (phone,))
    return rows


def pool_status(conn) -> dict:
    quiet_since = time.time() - DID_QUARANTINE_DAYS * 86400
    q = lambda s, *a: conn.execute(s, a).fetchone()[0]
    return {
        "total":       q("SELECT COUNT(*) FROM did_pool"),
        "assigned":    q("SELECT COUNT(*) FROM did_pool WHERE assigned_to IS NOT NULL"),
        "available":   q("SELECT COUNT(*) FROM did_pool WHERE assigned_to IS NULL "
                         "AND (last_call_at IS NULL OR last_call_at < ?)", quiet_since),
        "quarantined": q("SELECT COUNT(*) FROM did_pool WHERE assigned_to IS NULL "
                         "AND last_call_at >= ?", quiet_since),
        # Users who need their own DID but don't have one: non-Diversion carrier on the
        # shared DID, or still sharing a DID the pool says belongs to someone else.
        # Only well-formed Israeli mobiles: token_server never gives anyone else a
        # dedicated DID (_is_il_mobile), so foreign/typo numbers aren't waiting for one.
        "waiting":     q("SELECT COUNT(*) FROM users u WHERE u.uninstalled_at IS NULL "
                         "AND u.token_dead_at IS NULL "
                         "AND u.phone_number GLOB '9725[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]' AND ("
                         "(u.did_number IS NULL AND u.carrier_safe = 0) OR "
                         "EXISTS (SELECT 1 FROM did_pool p WHERE p.did_number = u.did_number "
                         "AND COALESCE(p.assigned_to,'') != u.phone_number))"),
    }


def send_admin_sms(body: str):
    try:
        admin = open(ADMIN_PHONE_FILE).read().strip()
    except OSError:
        log.warning("no %s — alert not sent: %s", ADMIN_PHONE_FILE, body)
        return
    try:
        from twilio.rest import Client
        sid      = open("/opt/vocaguard/twilio_sid.txt").read().strip()
        tok      = open("/opt/vocaguard/twilio_token.txt").read().strip()
        from_num = open("/opt/vocaguard/twilio_number.txt").read().strip()
        m = Client(sid, tok).messages.create(to=admin, from_=from_num, body=body)
        log.info("admin SMS sent sid=%s", m.sid)
    except Exception as e:
        log.error("admin SMS failed: %s", e)


def main():
    conn = sqlite3.connect(DB_PATH, timeout=30)
    dead, checked, newly = check_dead_tokens(conn)
    reclaimed = reclaim(conn)
    st = pool_status(conn)
    log.info("dead_tokens=%d newly_dead=%d reclaimed=%d pool=%s%s", dead, len(newly),
             len(reclaimed), st, " (DRY RUN)" if DRY else "")
    if DRY:
        conn.rollback()
        conn.close()
        return
    conn.commit()
    conn.close()
    send_uninstall_sms(newly, checked)
    # Waiting users with free DIDs just need their app to re-register (DidSyncWorker)
    # — not a reason to buy more. Alert only when the pool is low or can't cover them.
    if st["available"] < LOW_POOL_THRESHOLD or st["waiting"] > st["available"]:
        send_admin_sms(
            f"VocaGuard DIDs: {st['available']} free, {st['waiting']} user(s) waiting for "
            f"a DID, {st['quarantined']} in quarantine, {st['assigned']}/{st['total']} assigned. "
            f"Buy DIDs in DIDWW and add them to did_pool."
        )


if __name__ == "__main__":
    main()
