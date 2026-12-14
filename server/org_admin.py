#!/usr/bin/env python3
"""Command-line admin for organizations until the web dashboard exists.

Run on the server with the venv python (as root):
  /opt/vocaguard-venv/bin/python3 /opt/vocaguard/org_admin.py list
  ... create "Acme Ltd" --seats 20 [--plan pilot]
  ... invite ORG_ID [--uses N] [--days D]
  ... members ORG_ID
  ... alerts ORG_ID [--days 30]
  ... add-admin ORG_ID EMAIL --phone +9725XXXXXXXX [--role admin|viewer]
  ... admins ORG_ID
  ... seats ORG_ID N
  ... status ORG_ID active|suspended
  ... remove PHONE                (take a member out of their organization)
  ... revoke CODE
"""
import argparse
import sys
import time
from datetime import datetime

sys.path.insert(0, "/opt/vocaguard")
import org_store  # noqa: E402


def _ts(t):
    return datetime.fromtimestamp(t).strftime("%Y-%m-%d %H:%M") if t else "-"


def main(argv=None):
    ap = argparse.ArgumentParser(description="VocaGuard organizations admin")
    ap.add_argument("--db", default=org_store.DB_PATH)
    sub = ap.add_subparsers(dest="cmd", required=True)
    sub.add_parser("list")
    c = sub.add_parser("create"); c.add_argument("name"); c.add_argument("--seats", type=int, default=5)
    c.add_argument("--plan", default="pilot")
    i = sub.add_parser("invite"); i.add_argument("org_id", type=int)
    i.add_argument("--uses", type=int); i.add_argument("--days", type=float)
    m = sub.add_parser("members"); m.add_argument("org_id", type=int)
    a = sub.add_parser("alerts"); a.add_argument("org_id", type=int); a.add_argument("--days", type=float, default=30)
    ad = sub.add_parser("add-admin"); ad.add_argument("org_id", type=int); ad.add_argument("email")
    ad.add_argument("--phone", required=True, help="mobile for the sign-in SMS code, e.g. +972521234567")
    ad.add_argument("--role", choices=["admin", "viewer"], default="admin")
    adl = sub.add_parser("admins"); adl.add_argument("org_id", type=int)
    s = sub.add_parser("seats"); s.add_argument("org_id", type=int); s.add_argument("n", type=int)
    st = sub.add_parser("status"); st.add_argument("org_id", type=int)
    st.add_argument("value", choices=["active", "suspended"])
    r = sub.add_parser("remove"); r.add_argument("phone")
    rv = sub.add_parser("revoke"); rv.add_argument("code")
    args = ap.parse_args(argv)

    conn = org_store.connect(args.db)
    org_store.ensure_tables(conn)
    try:
        if args.cmd == "list":
            for oid, name, seats, plan, status, created in conn.execute(
                    "SELECT id, name, seat_limit, plan, status, created_at FROM organizations ORDER BY id"):
                print(f"{oid:>3}  {name:<30} seats {org_store.seats_used(conn, oid)}/{seats:<4} "
                      f"{plan:<8} {status:<9} created {_ts(created)}")
                for code, uses, mx, exp, rev in conn.execute(
                        "SELECT code, uses, max_uses, expires_at, revoked_at FROM org_invites "
                        "WHERE org_id=? ORDER BY created_at", (oid,)):
                    state = "revoked" if rev else ("expired" if exp and exp < time.time() else "valid")
                    print(f"       invite {org_store.format_code(code)}  used {uses}"
                          f"{'/' + str(mx) if mx is not None else ''}  expires {_ts(exp)}  {state}")
        elif args.cmd == "create":
            oid = org_store.create_org(conn, args.name, args.seats, args.plan)
            print(f"created organization {oid}: {args.name} ({args.seats} seats)")
        elif args.cmd == "invite":
            code = org_store.create_invite(conn, args.org_id, args.uses, args.days)
            print(f"invite code: {org_store.format_code(code)}")
        elif args.cmd == "members":
            for phone, role, joined in conn.execute(
                    "SELECT phone_number, role, joined_at FROM org_members WHERE org_id=? "
                    "ORDER BY joined_at", (args.org_id,)):
                print(f"{org_store.mask_phone(phone):<16} …{phone[-4:]}  {role:<7} joined {_ts(joined)}")
        elif args.cmd == "alerts":
            for row in conn.execute(
                    "SELECT created_at, phone_number, source, scam_type, confidence, status, "
                    "caller_masked, reason FROM alerts WHERE org_id=? AND created_at > ? "
                    "ORDER BY created_at DESC", (args.org_id, time.time() - args.days * 86400)):
                t, phone, src, typ, conf, status, caller, reason = row
                print(f"{_ts(t)}  …{phone[-4:]}  {typ:<20} {conf if conf is not None else '-':<6} "
                      f"{status:<11} {src:<22} caller {caller}  {(reason or '')[:80]}")
        elif args.cmd == "add-admin":
            phone = "".join(c for c in args.phone if c.isdigit())
            if phone.startswith("0"):
                phone = "972" + phone[1:]
            if len(phone) < 10:
                print("bad phone number")
                return 1
            conn.execute("INSERT INTO org_admins (org_id, email, role, created_at, phone) "
                         "VALUES (?, ?, ?, ?, ?)",
                         (args.org_id, args.email.strip().lower(), args.role, time.time(), phone))
            org_store.audit(conn, args.org_id, "cli", "admin_added", f"{args.email} role={args.role}")
            conn.commit()
            print("admin added")
        elif args.cmd == "admins":
            for email, role, phone, last in conn.execute(
                    "SELECT email, role, phone, last_login_at FROM org_admins WHERE org_id=? ORDER BY id",
                    (args.org_id,)):
                print(f"{email:<35} {role:<7} {org_store.mask_phone(phone)}  last login {_ts(last)}")
        elif args.cmd == "seats":
            conn.execute("UPDATE organizations SET seat_limit=? WHERE id=?", (args.n, args.org_id))
            org_store.audit(conn, args.org_id, "cli", "seats_changed", str(args.n))
            conn.commit()
            print(f"seats = {args.n} (in use: {org_store.seats_used(conn, args.org_id)})")
        elif args.cmd == "status":
            conn.execute("UPDATE organizations SET status=? WHERE id=?", (args.value, args.org_id))
            org_store.audit(conn, args.org_id, "cli", "status_changed", args.value)
            conn.commit()
            print(f"status = {args.value}")
        elif args.cmd == "remove":
            print("removed" if org_store.leave_org(conn, args.phone, actor="cli") else "not a member")
        elif args.cmd == "revoke":
            code = org_store.normalize_code(args.code)
            row = conn.execute("SELECT org_id FROM org_invites WHERE code=?", (code,)).fetchone()
            if not row:
                print("no such code")
                return 1
            conn.execute("UPDATE org_invites SET revoked_at=? WHERE code=?", (time.time(), code))
            org_store.audit(conn, row[0], "cli", "invite_revoked", org_store.format_code(code))
            conn.commit()
            print("revoked")
    finally:
        conn.close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
