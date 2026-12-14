"""Build a demo database for the dashboard (local development and sales demos).

    python seed_demo.py /path/to/demo.db

Creates minimal users/call_events tables plus a realistic organization
("Demo Ltd": 12 employees, alerts over 60 days). Never point it at the live
users.db: it refuses an existing file that already has real users in it.
"""
import os
import random
import sqlite3
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
import org_store  # noqa: E402

PEOPLE = ["Dana, Finance", "Yossi, Finance", "Noa, Accounting", "Avi, CEO office", "Maya, HR",
          "Eitan, Procurement", "Shira, Sales", "Omer, Sales", "Lior, IT", "Tamar, Legal",
          "Ron, Operations", "Gal, Customer care"]
TYPES = [("SOCIAL_ENGINEERING", "Caller claimed to be the CEO and asked for an urgent transfer to a new supplier account."),
         ("BANK_FRAUD", "Asked to move money to a 'safe account' and to read out a one-time code."),
         ("PHISHING", "Said the supplier's bank details changed and asked for the company's account login."),
         ("TECH_SUPPORT", "Claimed to be Microsoft support and asked to install a remote-access app."),
         ("INVESTMENT_SCAM", "Promised guaranteed returns on a crypto platform and asked for a deposit."),
         ("IRS_SCAM", "Claimed to be from the tax authority, threatened a fine unless paid by card.")]


def main(path):
    if os.path.exists(path):
        c = sqlite3.connect(path)
        try:
            n = c.execute("SELECT COUNT(*) FROM users").fetchone()[0]
        except sqlite3.Error:
            n = 0
        c.close()
        if n and not path.endswith("demo.db"):
            sys.exit("refusing: this database already has users (only seed a demo.db)")
        os.remove(path)
    rnd = random.Random(7)
    conn = org_store.connect(path)
    conn.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, phone_number TEXT UNIQUE, "
                 "uninstalled_at REAL, token_dead_at REAL, last_seen REAL)")
    conn.execute("CREATE TABLE call_events (channel TEXT PRIMARY KEY, phone_number TEXT, pushed_at REAL, "
                 "accepted_at REAL)")
    org_store.ensure_tables(conn)
    now = time.time()
    org = org_store.create_org(conn, "Demo Ltd", seat_limit=15, plan="business")
    other = org_store.create_org(conn, "Other Co", seat_limit=3)
    code = org_store.create_invite(conn, org, days=30)
    phones = []
    for i, label in enumerate(PEOPLE):
        phone = f"97252{1000000 + i * 7919:07d}"
        phones.append(phone)
        removed = now - 3 * 86400 if i == 10 else None
        conn.execute("INSERT INTO users (phone_number, uninstalled_at, last_seen) VALUES (?, ?, ?)",
                     (phone, removed, now - rnd.randint(0, 3) * 86400))
        org_store.join_org(conn, phone, code)
        conn.execute("UPDATE org_members SET label=?, joined_at=? WHERE phone_number=?",
                     (label, now - 70 * 86400, phone))
        quiet = i in (9, 10)    # no calls lately: shows in "needs attention"
        for d in range(60):
            if quiet and d < 12:
                continue
            for k in range(rnd.randint(0, 4)):
                t = now - d * 86400 - rnd.randint(0, 80000)
                conn.execute("INSERT INTO call_events VALUES (?, ?, ?, ?)",
                             (f"c{i}-{d}-{k}", phone, t, t + 5))
    # Alerts
    callers = [f"9725{rnd.randint(10000000, 99999999)}" for _ in range(30)] + ["442079460123"]
    for n in range(41):
        i = rnd.randrange(len(phones))
        stype, reason = rnd.choice(TYPES)
        aid = org_store.record_alert(conn, phones[i], rnd.choice(callers),
                                     rnd.choice(["llm-judge", "llm-judge", "keywords-whisper"]),
                                     stype, rnd.uniform(0.78, 0.99), reason, key_path=__file__)
        t = now - rnd.uniform(0, 59) * 86400
        status = rnd.choices(["open", "handled", "false_alarm"], [3, 6, 1])[0] if t < now - 2 * 86400 else "open"
        conn.execute("UPDATE alerts SET created_at=?, status=? WHERE id=?", (t, status, aid))
    org_store.apply_feedback(conn, phones[3], "scam", "0547770000", "SOCIAL_ENGINEERING")
    # An admin for each org (sign-in code is printed by the dev server)
    for oid, email in ((org, "demo@vocaguard.com"), (other, "other@example.com")):
        conn.execute("INSERT INTO org_admins (org_id, email, role, created_at, phone) VALUES (?, ?, 'admin', ?, ?)",
                     (oid, email, now, "972500000000"))
    conn.execute("INSERT INTO org_admins (org_id, email, role, created_at, phone) VALUES (?, ?, 'viewer', ?, ?)",
                 (org, "viewer@vocaguard.com", now, "972500000001"))
    for kind, target, label, types in (("sms", "972500000000", "Security team phone", None),
                                       ("webhook", "https://hooks.example.com/vocaguard", "SIEM", None),
                                       ("sms", "972500000002", "CFO", "BANK_FRAUD,SOCIAL_ENGINEERING")):
        conn.execute("INSERT INTO org_notify (org_id, kind, target, label, types, secret, created_at, last_status, "
                     "last_at) VALUES (?, ?, ?, ?, ?, ?, ?, 'ok', ?)",
                     (org, kind, target, label, types, "whsec_demo" if kind == "webhook" else None, now, now - 3600))
    conn.execute("UPDATE alerts SET notified_at = created_at")
    conn.commit()
    conn.close()
    print(f"demo database: {path}\n  admin: demo@vocaguard.com  viewer: viewer@vocaguard.com\n"
          f"  invite: {org_store.format_code(code)}")


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "demo.db")
