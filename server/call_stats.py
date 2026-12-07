#!/opt/vocaguard-venv/bin/python3
"""Call-delivery and account-deletion report (added 2026-12-07).

    /opt/vocaguard-venv/bin/python3 /opt/vocaguard/call_stats.py [days]   (default 7)

Per user: how many forwarded calls were pushed, reached the app, rang on screen,
were answered, or were given up on by the caller, plus the calls that look like
delivery failures. Then the reasons people gave when deleting their account.

"resent" = the delivery watcher re-pushed an unacked call; "SMS" = it texted the
user about a call that never reached the app (notify_incoming.watch_delivery).

App acks (received/shown/declined/busy) exist only from app build 47 (1.0.35) on;
for older builds those columns stay empty, so "reached app" / "rang" read 0.
"""
import sqlite3, sys, time

DB_PATH = "/opt/vocaguard/data/users.db"

# A push the app hasn't acked within this many seconds counts as not delivered.
ACK_GRACE = 30


def fmt_time(ts):
    return time.strftime("%m-%d %H:%M", time.localtime(ts)) if ts else "-"


def main():
    days = float(sys.argv[1]) if len(sys.argv) > 1 else 7
    since = time.time() - days * 86400
    conn = sqlite3.connect(DB_PATH, timeout=30)
    conn.row_factory = sqlite3.Row
    rows = conn.execute(
        "SELECT e.*, u.sip_extension ext FROM call_events e "
        "LEFT JOIN users u ON u.phone_number = e.phone_number "
        "WHERE e.pushed_at > ? ORDER BY e.pushed_at", (since,)).fetchall()

    print(f"Forwarded calls, last {days:g} days ({len(rows)} total)\n")
    hdr = f"{'user':<16}{'calls':>6}{'push ok':>8}{'reached':>8}{'rang':>6}{'answered':>9}{'gave up':>8}{'declined':>9}{'busy':>6}{'resent':>7}{'SMS':>5}"
    print(hdr)
    print("-" * len(hdr))
    per_user = {}
    for r in rows:
        who = (r["ext"] or "?") + ("…" + r["phone_number"][-4:] if r["phone_number"] else "")
        per_user.setdefault(who, []).append(r)
    for who, rs in sorted(per_user.items(), key=lambda kv: -len(kv[1])):
        n = lambda f: sum(1 for r in rs if f(r))
        print(f"{who:<16}{len(rs):>6}"
              f"{n(lambda r: r['push_status'] == 'sent'):>8}"
              f"{n(lambda r: r['received_at']):>8}"
              f"{n(lambda r: r['shown_at']):>6}"
              f"{n(lambda r: r['accept_result'] == 'ok'):>9}"
              f"{n(lambda r: r['cancelled_at'] and not r['accepted_at']):>8}"
              f"{n(lambda r: r['declined_at']):>9}"
              f"{n(lambda r: r['busy_at']):>6}"
              f"{n(lambda r: r['resends']):>7}"
              f"{n(lambda r: r['sms_at']):>5}")

    # Delivery problems. "reached app" is only judged for users whose app acks at
    # all (build 47+), so old builds don't show up as false failures.
    acking = {r["phone_number"] for r in rows if r["received_at"]}
    problems = []
    now = time.time()
    for r in rows:
        if now - r["pushed_at"] < ACK_GRACE:
            continue
        who = (r["ext"] or "?") + ("…" + r["phone_number"][-4:] if r["phone_number"] else "")
        if r["push_status"] != "sent":
            problems.append((r, who, f"push {r['push_status']}"))
        elif r["phone_number"] in acking and not r["received_at"]:
            problems.append((r, who, "push never reached the app"))
        elif r["received_at"] and not r["shown_at"] and not r["busy_at"]:
            problems.append((r, who, "reached app but ring screen never showed"))
        elif r["accept_result"] == "gone":
            problems.append((r, who, "answered too late (caller already gone)"))
        elif r["accept_result"] == "ok" and not r["ended_at"] and now - r["accepted_at"] > 3600:
            problems.append((r, who, "answered but no call-end recorded"))
    print(f"\nPossible delivery failures: {len(problems)}")
    for r, who, why in problems:
        extra = (f" (resent {r['resends']}x)" if r["resends"] else "") + \
                (" [missed-call SMS sent]" if r["sms_at"] else "")
        print(f"  {fmt_time(r['pushed_at'])}  {who:<16} {why}{extra}")

    fb = conn.execute("SELECT reason, COUNT(*) n, ROUND(AVG(days_active), 1) avg_days "
                      "FROM deletion_feedback GROUP BY reason ORDER BY n DESC").fetchall()
    print(f"\nAccount deletion reasons (all time): {sum(r['n'] for r in fb)}")
    for r in fb:
        print(f"  {r['reason']:<10} {r['n']:>3}   avg account age {r['avg_days']} days")
    notes = conn.execute("SELECT created_at, reason, note FROM deletion_feedback "
                         "WHERE note IS NOT NULL ORDER BY created_at DESC LIMIT 10").fetchall()
    for r in notes:
        print(f"  {fmt_time(r['created_at'])} [{r['reason']}] {r['note']}")
    conn.close()


if __name__ == "__main__":
    main()
