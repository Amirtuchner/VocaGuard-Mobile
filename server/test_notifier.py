"""Tests for notifier.py on a temporary database. Run: python test_notifier.py"""
import hashlib
import hmac
import json
import os
import sys
import tempfile
import time
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import notifier  # noqa: E402
import org_store  # noqa: E402


class Fake:
    def __init__(self, fail=None):
        self.sent, self.fail = [], fail

    def __call__(self, *args):
        if self.fail:
            raise self.fail
        self.sent.append(args)


class NotifierTest(unittest.TestCase):
    def setUp(self):
        d = tempfile.mkdtemp()
        self.key = os.path.join(d, "key")
        open(self.key, "wb").write(b"k")
        self.conn = org_store.connect(os.path.join(d, "u.db"))
        self.conn.execute("CREATE TABLE users (id INTEGER PRIMARY KEY, phone_number TEXT UNIQUE)")
        for p in ("972501111111", "972502222222"):
            self.conn.execute("INSERT INTO users (phone_number) VALUES (?)", (p,))
        org_store.ensure_tables(self.conn)
        self.org = org_store.create_org(self.conn, "Acme", 5)
        code = org_store.create_invite(self.conn, self.org)
        org_store.join_org(self.conn, "972501111111", code)
        self.conn.execute("UPDATE org_members SET label='Dana, Finance'")
        self.now = time.time()
        self.ch = {"sms": Fake(), "email": Fake(), "webhook": Fake()}

    def add(self, kind, target, **kw):
        cols = {"org_id": self.org, "kind": kind, "target": target, "created_at": self.now,
                "secret": "whsec_test" if kind == "webhook" else None, **kw}
        cur = self.conn.execute(f"INSERT INTO org_notify ({','.join(cols)}) VALUES ({','.join('?' * len(cols))})",
                                tuple(cols.values()))
        self.conn.commit()
        return cur.lastrowid

    def alert(self, phone="972501111111", stype="BANK_FRAUD", conf=0.93, reason="transfer to a safe account"):
        return org_store.record_alert(self.conn, phone, "0541234567", "llm-judge", stype, conf, reason,
                                      key_path=self.key)

    def run_once(self, at=None):
        at = at or self.now
        notifier.queue_new_alerts(self.conn, at)
        notifier.process_due(self.conn, at, self.ch)

    def test_filters(self):
        all_ = self.add("sms", "972521234567")
        bank_only = self.add("email", "sec@acme.com", types="BANK_FRAUD")
        high = self.add("webhook", "https://example.com/h", min_confidence=0.95)
        off = self.add("sms", "972529999999", enabled=0)
        self.alert()
        self.alert(stype="PHISHING", conf=0.99)
        self.alert(phone="972502222222")            # not an org member: never notified
        self.run_once()
        got = {r[0] for r in self.conn.execute("SELECT notify_id FROM notify_deliveries WHERE status='sent'")}
        per = dict(self.conn.execute("SELECT notify_id, COUNT(*) FROM notify_deliveries GROUP BY notify_id").fetchall())
        self.assertEqual(per.get(all_), 2)
        self.assertEqual(per.get(bank_only), 1)
        self.assertEqual(per.get(high), 1)          # only the 0.99 one
        self.assertNotIn(off, got)
        self.run_once()                             # nothing is sent twice
        self.assertEqual(len(self.ch["sms"].sent), 2)

    def test_missed_and_old_and_closed(self):
        r = self.add("sms", "972521234567", include_missed=0)
        org_store.apply_feedback(self.conn, "972501111111", "scam", "0547770000", "UNKNOWN")
        old = self.alert()
        self.conn.execute("UPDATE alerts SET created_at=? WHERE id=?", (self.now - 7200, old))
        closed = self.alert()
        self.conn.execute("UPDATE alerts SET status='false_alarm' WHERE id=?", (closed,))
        self.conn.commit()
        self.run_once()
        self.assertEqual(self.ch["sms"].sent, [])
        self.conn.execute("UPDATE org_notify SET include_missed=1 WHERE id=?", (r,))
        org_store.apply_feedback(self.conn, "972501111111", "scam", "0547770000", "UNKNOWN")
        self.run_once()
        self.assertEqual(len(self.ch["sms"].sent), 1)
        self.assertIn("דיווח/ה", self.ch["sms"].sent[0][1])

    def test_retry_then_fail(self):
        self.add("webhook", "https://example.com/h")
        self.ch["webhook"] = Fake(notifier.DeliveryError("HTTP 503"))
        self.alert()
        self.run_once()
        d = self.conn.execute("SELECT status, attempts, next_at FROM notify_deliveries").fetchone()
        self.assertEqual(d[:2], ("pending", 1))
        self.assertAlmostEqual(d[2], self.now + 30, delta=1)
        t = self.now
        for _ in range(4):
            t += 4000
            notifier.process_due(self.conn, t, self.ch)
        d = self.conn.execute("SELECT status, attempts, error FROM notify_deliveries").fetchone()
        self.assertEqual(d, ("failed", 5, "HTTP 503"))
        self.assertTrue(self.conn.execute("SELECT last_status FROM org_notify").fetchone()[0].startswith("error"))

    def test_permanent_failure_and_recovery(self):
        self.add("webhook", "https://example.com/h")
        self.ch["webhook"] = Fake(notifier.DeliveryError("HTTP 404", permanent=True))
        self.alert()
        self.run_once()
        self.assertEqual(self.conn.execute("SELECT status FROM notify_deliveries").fetchone()[0], "failed")
        self.ch["webhook"] = Fake()
        self.alert()
        self.run_once()
        self.assertEqual(self.conn.execute("SELECT last_status FROM org_notify").fetchone()[0], "ok")

    def test_sms_hourly_cap(self):
        self.add("sms", "972521234567")
        for _ in range(notifier.SMS_PER_ORG_HOUR + 2):
            self.alert()
        for _ in range(3):
            self.run_once()
        self.assertEqual(len(self.ch["sms"].sent), notifier.SMS_PER_ORG_HOUR)

    def test_texts_and_privacy(self):
        sms = self.add("sms", "972521234567")
        mail = self.add("email", "sec@acme.com")
        self.alert()
        self.run_once()
        he_sms = self.ch["sms"].sent[0][1]
        self.assertIn("Dana, Finance", he_sms)
        self.assertIn("054-XXX-XX67", he_sms)
        self.assertIn("הונאת בנק", he_sms)
        self.assertNotIn("safe account", he_sms, "SMS never carries the AI reason")
        self.assertIn("transfer to a safe account", self.ch["email"].sent[0][2])
        # English + reason sharing off
        self.conn.execute("UPDATE organizations SET language='en', share_reason=0")
        self.conn.commit()
        self.ch = {"sms": Fake(), "email": Fake(), "webhook": Fake()}
        self.alert()
        self.run_once()
        self.assertIn("suspected scam call (Bank fraud) to Dana, Finance", self.ch["sms"].sent[0][1])
        self.assertNotIn("safe account", self.ch["email"].sent[0][2])
        self.assertTrue(sms and mail)

    def test_test_message(self):
        r = self.add("sms", "972521234567")
        self.conn.execute("INSERT INTO notify_deliveries (alert_id, notify_id, org_id, next_at, created_at) "
                          "VALUES (NULL, ?, ?, ?, ?)", (r, self.org, self.now, self.now))
        self.conn.commit()
        notifier.process_due(self.conn, self.now, self.ch)
        self.assertIn("Acme", self.ch["sms"].sent[0][1])

    def test_webhook_payload_and_signature(self):
        self.add("webhook", "https://example.com/h")
        self.alert()
        self.run_once()
        url, secret, payload = self.ch["webhook"].sent[0]
        self.assertEqual(payload["event"], "scam_alert")
        self.assertEqual(payload["member"]["name"], "Dana, Finance")
        self.assertEqual(payload["alert"]["caller"], "054-XXX-XX67")
        self.assertEqual(payload["alert"]["detected_by"], "ai")
        body = json.dumps(payload).encode()
        expect = "sha256=" + hmac.new(b"whsec_test", b"123." + body, hashlib.sha256).hexdigest()
        self.assertEqual(notifier.sign(secret, "123", body), expect)

    def test_ssrf_guard(self):
        for bad in ("http://example.com/h", "https://127.0.0.1/h", "https://10.0.0.5/h",
                    "https://169.254.169.254/latest", "https://[::1]/h", "https://192.168.1.1/",
                    "https://localhost/h", "ftp://example.com"):
            with self.assertRaises(notifier.DeliveryError, msg=bad):
                notifier.check_public_url(bad)
        self.assertEqual(notifier.check_public_url("https://1.1.1.1:8443/x?a=1"), ("1.1.1.1", 8443, "1.1.1.1", "/x?a=1"))

    def test_missing_smtp(self):
        notifier.SMTP_CONFIG = os.path.join(tempfile.mkdtemp(), "none.json")
        with self.assertRaises(notifier.DeliveryError) as e:
            notifier.send_email("a@b.c", "s", "b")
        self.assertTrue(e.exception.permanent)


if __name__ == "__main__":
    unittest.main(verbosity=1)
