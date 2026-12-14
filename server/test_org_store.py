"""Tests for org_store.py on a temporary database. Run: python test_org_store.py"""
import os
import sqlite3
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import org_store  # noqa: E402


class OrgStoreTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp()
        self.db = os.path.join(self.dir, "users.db")
        self.key = os.path.join(self.dir, "key")
        with open(self.key, "wb") as f:
            f.write(b"test-key")
        self.conn = org_store.connect(self.db)
        self.conn.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, phone_number TEXT UNIQUE)")
        for p in ("972501111111", "972502222222", "972503333333"):
            self.conn.execute("INSERT INTO users (phone_number) VALUES (?)", (p,))
        self.conn.commit()
        org_store.ensure_tables(self.conn)
        org_store.ensure_tables(self.conn)   # idempotent
        self.org = org_store.create_org(self.conn, "Acme", seat_limit=2)
        self.code = org_store.create_invite(self.conn, self.org)

    def tearDown(self):
        self.conn.close()

    def test_join_any_format_and_idempotent(self):
        r = org_store.join_org(self.conn, "+972-50-111-1111", org_store.format_code(self.code).lower())
        self.assertTrue(r["ok"], r)
        self.assertEqual(r["org_name"], "Acme")
        r2 = org_store.join_org(self.conn, "0501111111", self.code)
        self.assertTrue(r2["ok"] and r2.get("already"))
        self.assertEqual(org_store.seats_used(self.conn, self.org), 1)
        uses = self.conn.execute("SELECT uses FROM org_invites").fetchone()[0]
        self.assertEqual(uses, 1)

    def test_seats_full_and_errors(self):
        self.assertTrue(org_store.join_org(self.conn, "972501111111", self.code)["ok"])
        self.assertTrue(org_store.join_org(self.conn, "972502222222", self.code)["ok"])
        self.assertEqual(org_store.join_org(self.conn, "972503333333", self.code)["error"], "seats_full")
        self.assertEqual(org_store.join_org(self.conn, "972503333333", "XXXX-XXXX")["error"], "bad_code")
        self.assertEqual(org_store.join_org(self.conn, "972509999999", self.code)["error"], "no_user")
        other = org_store.create_org(self.conn, "Other", 5)
        c2 = org_store.create_invite(self.conn, other)
        self.assertEqual(org_store.join_org(self.conn, "972501111111", c2)["error"], "other_org")
        # failed joins must not leave a transaction open or bump counters
        self.assertFalse(self.conn.in_transaction)
        self.assertEqual(self.conn.execute("SELECT uses FROM org_invites WHERE code=?", (c2,)).fetchone()[0], 0)

    def test_expired_revoked_suspended(self):
        exp = org_store.create_invite(self.conn, self.org, max_uses=1)
        self.assertTrue(org_store.join_org(self.conn, "972501111111", exp)["ok"])
        self.assertEqual(org_store.join_org(self.conn, "972502222222", exp)["error"], "expired")
        self.conn.execute("UPDATE org_invites SET revoked_at=1 WHERE code=?", (self.code,))
        self.assertEqual(org_store.join_org(self.conn, "972502222222", self.code)["error"], "bad_code")
        c = org_store.create_invite(self.conn, self.org)
        self.conn.execute("UPDATE organizations SET status='suspended'")
        self.assertEqual(org_store.join_org(self.conn, "972502222222", c)["error"], "org_suspended")
        m = org_store.membership(self.conn, "972501111111")
        self.assertFalse(m["seat_active"])
        self.assertEqual(org_store.register_fields(self.conn, "972501111111"),
                         {"org": {"name": "Acme", "seat_active": False}})
        self.assertEqual(org_store.register_fields(self.conn, "972503333333"), {})

    def test_alert_privacy(self):
        org_store.join_org(self.conn, "972501111111", self.code)
        a = org_store.record_alert(self.conn, "+972501111111", "+972541234567", "llm-judge",
                                   "BANK_FRAUD", 0.93, ["transfer to a safe account"], key_path=self.key)
        b = org_store.record_alert(self.conn, "972502222222", "0541234567", "keywords-final",
                                   "BANK_FRAUD", 0.8, ["safe account"], key_path=self.key)
        rows = {r[0]: r for r in self.conn.execute(
            "SELECT id, org_id, reason, caller_masked, caller_hash FROM alerts")}
        self.assertEqual(rows[a][1], self.org)
        self.assertEqual(rows[a][2], "transfer to a safe account")
        self.assertIsNone(rows[b][1])
        self.assertIsNone(rows[b][2], "consumer alerts must not keep call text")
        self.assertEqual(rows[a][3], "054-XXX-XX67")
        self.assertEqual(rows[a][4], rows[b][4], "same caller, same hash in any format")
        self.assertEqual(org_store.mask_phone(""), "hidden")
        self.assertEqual(org_store.mask_phone("+442079460123"), "+442…23")

    def test_share_reason_off(self):
        org_store.join_org(self.conn, "972501111111", self.code)
        self.conn.execute("UPDATE organizations SET share_reason=0")
        a = org_store.record_alert(self.conn, "972501111111", "0541234567", "llm-judge", "X", 0.9,
                                   "quote", key_path=self.key)
        self.assertIsNone(self.conn.execute("SELECT reason FROM alerts WHERE id=?", (a,)).fetchone()[0])

    def test_purge(self):
        org_store.join_org(self.conn, "972501111111", self.code)
        old = time.time() - 40 * 86400
        for phone, org in (("972501111111", self.org), ("972502222222", None)):
            self.conn.execute("INSERT INTO alerts (phone_number, org_id, created_at) VALUES (?, ?, ?)",
                              (phone, org, old))
        org_store.purge_alerts(self.conn)
        left = self.conn.execute("SELECT phone_number FROM alerts").fetchall()
        self.assertEqual(left, [("972501111111",)], "org alerts kept 365 d, consumer 30 d")
        self.conn.execute("UPDATE organizations SET alert_retention_days=7")
        org_store.purge_alerts(self.conn)
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM alerts").fetchone()[0], 0)

    def test_feedback_and_forget(self):
        org_store.join_org(self.conn, "972501111111", self.code)
        a = org_store.record_alert(self.conn, "972501111111", "0541234567", "llm-judge", "X", 0.9,
                                   key_path=self.key)
        org_store.apply_feedback(self.conn, "+972501111111", "not_scam")
        self.assertEqual(self.conn.execute("SELECT status FROM alerts WHERE id=?", (a,)).fetchone()[0],
                         "false_alarm")
        org_store.apply_feedback(self.conn, "972501111111", "scam", "0549999999", "IMPERSONATION")
        self.assertEqual(self.conn.execute(
            "SELECT COUNT(*) FROM alerts WHERE status='missed' AND org_id=?", (self.org,)).fetchone()[0], 1)
        org_store.forget_user(self.conn, "972501111111")
        self.conn.commit()
        self.assertIsNone(org_store.membership(self.conn, "972501111111"))
        self.assertEqual(self.conn.execute("SELECT COUNT(*) FROM alerts").fetchone()[0], 0)
        actions = [r[0] for r in self.conn.execute("SELECT action FROM audit_log ORDER BY id")]
        self.assertIn("member_deleted_account", actions)

    def test_leave(self):
        org_store.join_org(self.conn, "972501111111", self.code)
        self.assertTrue(org_store.leave_org(self.conn, "0501111111"))
        self.assertFalse(org_store.leave_org(self.conn, "0501111111"))
        self.assertEqual(org_store.seats_used(self.conn, self.org), 0)


if __name__ == "__main__":
    unittest.main(verbosity=1)
