#!/opt/vocaguard-venv/bin/python3
"""Weekly VocaGuard health + detection report (vocaguard-weekly-report.timer, 2026-12-13).

Writes the full report to /var/log/vocaguard_weekly.log and texts the admin a short
version. Most important line: installed users whose phone forwarded NO call this week
- in Nov-Dec 2026 two real users went 3 weeks without a single forwarded call (a 15 s
silent-answer bug on dedicated DIDs) and nobody noticed.

Usage: weekly_report.py [--no-sms] [--days N]
"""
import sys, re, glob, gzip, time, sqlite3, statistics, datetime as dt

DB_PATH          = "/opt/vocaguard/data/users.db"
ADMIN_PHONE_FILE = "/opt/vocaguard/admin_phone.txt"
REPORT_LOG       = "/var/log/vocaguard_weekly.log"
DAYS = int(sys.argv[sys.argv.index("--days") + 1]) if "--days" in sys.argv else 7
NOW = time.time()
SINCE = NOW - DAYS * 86400
SINCE_DT = dt.datetime.fromtimestamp(SINCE, dt.timezone.utc).strftime("%Y-%m-%d %H:%M:%S")


def log_lines(pattern):
    for f in sorted(glob.glob(pattern)):
        opener = gzip.open if f.endswith(".gz") else open
        try:
            with opener(f, "rt", errors="replace") as h:
                for line in h:
                    if line[:19] >= SINCE_DT:
                        yield line
        except Exception:
            pass


def q(conn, sql, args=()):
    try:
        return conn.execute(sql, args).fetchall()
    except sqlite3.Error:
        return []


def main():
    conn = sqlite3.connect(DB_PATH, timeout=30)
    out = []
    p = out.append

    # Users
    total = q(conn, "SELECT COUNT(*) FROM users")[0][0]
    live = q(conn, "SELECT phone_number, created_at FROM users WHERE uninstalled_at IS NULL AND token_dead_at IS NULL")
    wau = q(conn, "SELECT COUNT(*) FROM users WHERE last_seen > ?", (SINCE,))[0][0]
    new = q(conn, "SELECT COUNT(*) FROM users WHERE created_at > ?", (SINCE_DT,))[0][0]
    gone = q(conn, "SELECT COUNT(*) FROM users WHERE COALESCE(uninstalled_at, token_dead_at) > ?", (SINCE,))[0][0]
    deleted = q(conn, "SELECT COUNT(*) FROM deletion_feedback WHERE created_at > ?", (SINCE,))[0][0]
    p(f"USERS: {total} registered, {len(live)} installed, {wau} active this week, "
      f"+{new} new, -{gone} uninstalled, {deleted} deleted in app")

    # Forwarding health: installed users with no forwarded call this week
    calls_by_user = dict(q(conn, "SELECT phone_number, COUNT(*) FROM call_events "
                                 "WHERE pushed_at > ? AND phone_number IS NOT NULL GROUP BY phone_number", (SINCE,)))
    silent = [ph for ph, created in live
              if calls_by_user.get(ph, 0) == 0 and created < SINCE_DT]
    p(f"NO CALLS THIS WEEK (installed >{DAYS}d, forwarding probably off): "
      + (", ".join("…" + ph[-4:] for ph in silent) if silent else "none"))

    # Calls
    ce = q(conn, "SELECT COUNT(*), SUM(accepted_at IS NOT NULL), SUM(declined_at IS NOT NULL), "
                 "SUM(cancelled_at IS NOT NULL AND accepted_at IS NULL), SUM(push_status != 'sent'), "
                 "SUM(received_at IS NULL AND push_status = 'sent') "
                 "FROM call_events WHERE pushed_at > ?", (SINCE,))[0]
    p(f"CALLS: {ce[0] or 0} forwarded, {ce[1] or 0} answered, {ce[2] or 0} declined, "
      f"{ce[3] or 0} caller hung up before answer, {ce[4] or 0} no app to ring, "
      f"{ce[5] or 0} push never reached the phone")

    # Detection
    screened = alerts = judge_alerts = 0
    alert_secs = []
    for line in log_lines("/var/log/vocaguard_agi.log*"):
        if "BG detector started" in line:
            screened += 1
        elif "BG FCM sent" in line:
            alerts += 1
            m = re.search(r" at (\d+)s", line)
            if m:
                alert_secs.append(int(m.group(1)))
        elif "LLM judge" in line and "alert=True" in line:
            judge_alerts += 1
    lat = (f", median {statistics.median(alert_secs):.0f}s into the call (n={len(alert_secs)})"
           if alert_secs else "")
    p(f"DETECTION: {screened} calls screened, {alerts} scam alerts sent{lat}, "
      f"{judge_alerts} AI-judge scam verdicts")

    spread = sum(1 for line in log_lines("/var/log/vocaguard_notify.log*") if "caller spread:" in line)
    p(f"SUSPICIOUS CALLERS (rang 3+ users in 24 h): {spread} calls flagged before answer")

    fb = dict(((lab, src), n) for lab, src, n in q(
        conn, "SELECT label, source, COUNT(*) FROM call_feedback WHERE ts > ? GROUP BY label, source", (SINCE,)))
    p(f"USER FEEDBACK: {fb.get(('scam', 'post_call'), 0)} missed scams reported, "
      f"{fb.get(('not_scam', 'alert'), 0)} false alarms reported")

    reasons = q(conn, "SELECT reason, COUNT(*) FROM deletion_feedback WHERE created_at > ? GROUP BY reason", (SINCE,))
    if reasons:
        p("LEAVE REASONS: " + ", ".join(f"{r} {n}" for r, n in reasons))
    conn.close()

    header = f"=== VocaGuard weekly report {dt.datetime.now(dt.timezone.utc):%Y-%m-%d %H:%M} UTC (last {DAYS} days) ==="
    report = header + "\n" + "\n".join(out) + "\n"
    print(report)
    if "--no-sms" in sys.argv:
        return
    try:
        with open(REPORT_LOG, "a") as f:
            f.write(report + "\n")
    except OSError as e:
        print(f"report log not written: {e}")

    # Short SMS for the admin
    try:
        sys.path.insert(0, "/opt/vocaguard")
        import sms_sender
        admin = open(ADMIN_PHONE_FILE).read().strip()
        sms = (f"VocaGuard week: {wau} active/{len(live)} installed, +{new} -{gone}. "
               f"Calls {ce[0] or 0}, answered {ce[1] or 0}. Screened {screened}, alerts {alerts}. "
               f"No calls: {', '.join(ph[-4:] for ph in silent) or 'none'}. Full: {REPORT_LOG}")
        sms_sender.send(admin, sms[:300])
    except Exception as e:
        print(f"admin SMS not sent: {e}")


if __name__ == "__main__":
    main()
