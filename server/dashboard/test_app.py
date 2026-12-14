"""Dashboard API tests on a fresh demo database. Run: python test_app.py"""
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
TMP = tempfile.mkdtemp()
DB = os.path.join(TMP, "demo.db")
os.environ["VG_DB"] = DB
os.environ["VG_DASH_DEV"] = "1"
os.environ["VG_SMTP_CONFIG"] = os.path.join(TMP, "no-smtp.json")
sys.path.insert(0, HERE)
import seed_demo  # noqa: E402

seed_demo.main(DB)
import app as dash  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

CODES = {}
dash._send_code = lambda phone, code: CODES.__setitem__(phone, code)
H = {"X-VG-Dash": "1"}


def login(client, email, phone="972500000000"):
    r = client.post("/api/login/start", json={"email": email}, headers=H)
    assert r.status_code == 200, r.text
    r = client.post("/api/login/verify", json={"email": email, "code": CODES[phone]}, headers=H)
    assert r.status_code == 200, r.text
    return client


class DashTest(unittest.TestCase):
    def setUp(self):
        dash._hits.clear()

    def test_signed_out(self):
        c = TestClient(dash.app)
        self.assertEqual(c.get("/api/overview").status_code, 401)
        self.assertEqual(c.get("/api/me").status_code, 401)

    def test_csrf_header_required(self):
        c = TestClient(dash.app)
        self.assertEqual(c.post("/api/login/start", json={"email": "x@y.z"}).status_code, 403)

    def test_unknown_email_same_answer(self):
        c = TestClient(dash.app)
        r = c.post("/api/login/start", json={"email": "nobody@nowhere.com"}, headers=H)
        self.assertEqual(r.status_code, 200)
        self.assertTrue(r.json()["sent"])

    def test_wrong_code_then_lockout(self):
        c = TestClient(dash.app)
        c.post("/api/login/start", json={"email": "demo@vocaguard.com"}, headers=H)
        good = CODES["972500000000"]
        bad = "000000" if good != "000000" else "111111"
        for _ in range(5):
            self.assertEqual(c.post("/api/login/verify", json={"email": "demo@vocaguard.com", "code": bad},
                                    headers=H).status_code, 401)
        r = c.post("/api/login/verify", json={"email": "demo@vocaguard.com", "code": good}, headers=H)
        self.assertEqual(r.json()["detail"], "code_expired")

    def test_overview_members_alerts(self):
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        me = c.get("/api/me").json()
        self.assertEqual(me["org"]["name"], "Demo Ltd")
        ov = c.get("/api/overview?days=30").json()
        self.assertEqual(ov["seats"]["limit"], 15)
        self.assertIn(ov["seats"]["used"], (11, 12))   # another test removes one member
        self.assertGreater(ov["calls_checked"], 100)
        self.assertEqual(len(ov["series"]), 30)
        statuses = {a["status"] for a in ov["attention"]}
        self.assertIn("app_removed", statuses)
        self.assertIn("no_recent_calls", statuses)
        m = c.get("/api/members").json()
        self.assertEqual(len(m["members"]), ov["seats"]["used"])
        self.assertTrue(all("XXX" in x["phone"] for x in m["members"]))
        al = c.get("/api/alerts?days=90").json()
        self.assertGreater(al["total"], 30)
        self.assertTrue(any(i["status"] == "missed" for i in al["items"]))

    def test_alert_status_and_audit(self):
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        aid = c.get("/api/alerts?status=open").json()["items"][0]["id"]
        self.assertEqual(c.post(f"/api/alerts/{aid}/status", json={"status": "handled"}, headers=H).status_code, 200)
        self.assertEqual(c.post(f"/api/alerts/{aid}/status", json={"status": "bogus"}, headers=H).status_code, 400)
        acts = [a["action"] for a in c.get("/api/activity").json()["items"]]
        self.assertIn("alert_status", acts)
        self.assertIn("admin_login", acts)

    def test_org_isolation(self):
        demo = login(TestClient(dash.app), "demo@vocaguard.com")
        aid = demo.get("/api/alerts").json()["items"][0]["id"]
        mid = demo.get("/api/members").json()["members"][0]["id"]
        other = login(TestClient(dash.app), "other@example.com")
        self.assertEqual(other.get("/api/alerts").json()["total"], 0)
        self.assertEqual(other.get("/api/members").json()["members"], [])
        self.assertEqual(other.post(f"/api/alerts/{aid}/status", json={"status": "handled"}, headers=H).status_code, 404)
        self.assertEqual(other.post(f"/api/members/{mid}/remove", headers=H).status_code, 404)
        self.assertEqual(other.post("/api/switch-org", json={"admin_id": 1}, headers=H).status_code, 404)

    def test_viewer_read_only(self):
        v = login(TestClient(dash.app), "viewer@vocaguard.com", "972500000001")
        self.assertEqual(v.get("/api/overview").status_code, 200)
        aid = v.get("/api/alerts").json()["items"][0]["id"]
        self.assertEqual(v.post(f"/api/alerts/{aid}/status", json={"status": "handled"}, headers=H).status_code, 403)
        self.assertEqual(v.post("/api/invites", json={}, headers=H).status_code, 403)

    def test_invites_label_remove(self):
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        code = c.post("/api/invites", json={"max_uses": 3, "days": 7}, headers=H).json()["code"]
        self.assertRegex(code, r"^[A-Z2-9]{4}-[A-Z2-9]{4}$")
        self.assertEqual(c.post(f"/api/invites/{code}/revoke", headers=H).status_code, 200)
        mid = c.get("/api/members").json()["members"][-1]["id"]
        self.assertEqual(c.post(f"/api/members/{mid}/label", json={"label": "  New   Name "}, headers=H).status_code, 200)
        self.assertTrue(any(m["label"] == "New Name" for m in c.get("/api/members").json()["members"]))
        self.assertEqual(c.post(f"/api/members/{mid}/remove", headers=H).status_code, 200)
        self.assertEqual(c.get("/api/members").json()["seats"]["used"], 11)

    def test_notify_crud(self):
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        n = c.get("/api/notify").json()
        self.assertEqual(len(n["recipients"]), 3)
        self.assertIn("SOCIAL_ENGINEERING", n["scam_types"])
        r = c.post("/api/notify", json={"kind": "sms", "target": "052-555-1234", "label": "Night shift",
                                        "types": ["BANK_FRAUD"], "min_confidence": 0.8}, headers=H)
        self.assertEqual(r.status_code, 200, r.text)
        rid = r.json()["id"]
        self.assertEqual(c.post("/api/notify", json={"kind": "sms", "target": "0525551234"}, headers=H).status_code, 409)
        for bad in ({"kind": "webhook", "target": "http://x.com/h"}, {"kind": "webhook", "target": "https://127.0.0.1/h"},
                    {"kind": "webhook", "target": "https://localhost/h"}, {"kind": "sms", "target": "123"},
                    {"kind": "sms", "target": "0521234567", "types": ["NOPE"]}, {"kind": "fax", "target": "1"}):
            self.assertEqual(c.post("/api/notify", json=bad, headers=H).status_code, 400, bad)
        self.assertEqual(c.post("/api/notify", json={"kind": "email", "target": "a@b.co"}, headers=H).json()["detail"],
                         "email_unavailable")
        wh = c.post("/api/notify", json={"kind": "webhook", "target": "https://hooks.example.org/x"}, headers=H).json()
        self.assertTrue(wh["secret"].startswith("whsec_"))
        new_secret = c.post(f"/api/notify/{wh['id']}/rotate-secret", headers=H).json()["secret"]
        self.assertNotEqual(new_secret, wh["secret"])
        self.assertEqual(c.post(f"/api/notify/{rid}/update", json={"enabled": False, "types": []}, headers=H).status_code, 200)
        got = {x["id"]: x for x in c.get("/api/notify").json()["recipients"]}[rid]
        self.assertEqual((got["enabled"], got["types"], got["target"]), (False, [], "+972525551234"))
        self.assertEqual(c.post(f"/api/notify/{rid}/test", headers=H).status_code, 200)
        items = c.get("/api/notify/deliveries").json()["items"]
        self.assertTrue(items[0]["test"])
        self.assertEqual(c.post(f"/api/notify/{rid}/delete", headers=H).status_code, 200)
        self.assertEqual(c.post("/api/settings", json={"language": "en"}, headers=H).status_code, 200)
        self.assertEqual(c.get("/api/notify").json()["language"], "en")

    def test_notify_isolation_and_roles(self):
        demo = login(TestClient(dash.app), "demo@vocaguard.com")
        rid = demo.get("/api/notify").json()["recipients"][0]["id"]
        other = login(TestClient(dash.app), "other@example.com")
        self.assertEqual(other.get("/api/notify").json()["recipients"], [])
        for path in (f"/api/notify/{rid}/delete", f"/api/notify/{rid}/test", f"/api/notify/{rid}/rotate-secret"):
            self.assertEqual(other.post(path, headers=H).status_code, 404, path)
        self.assertEqual(other.get("/api/notify/deliveries").json()["items"], [])
        v = login(TestClient(dash.app), "viewer@vocaguard.com", "972500000001")
        self.assertTrue(all(x["secret"] is None for x in v.get("/api/notify").json()["recipients"]))
        self.assertEqual(v.post(f"/api/notify/{rid}/test", headers=H).status_code, 403)
        self.assertEqual(v.post("/api/notify", json={"kind": "sms", "target": "0521112222"}, headers=H).status_code, 403)

    def test_report_and_csv(self):
        import time as _t
        from datetime import datetime as _dt
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        month = _dt.now(dash.TZ).strftime("%Y-%m")
        r = c.get(f"/api/report?month={month}").json()
        self.assertEqual(r["organization"], "Demo Ltd")
        self.assertGreater(r["calls_checked"], 0)
        self.assertEqual(r["previous"]["month"][:4].isdigit(), True)
        self.assertTrue(all(x["alerts"] > 1 for x in r["repeat_callers"]))
        self.assertEqual(c.get("/api/report?month=2026-13").status_code, 400)
        self.assertEqual(c.get("/api/report?month=junk").status_code, 400)
        mid = c.get("/api/members").json()["members"][0]["id"]
        c.post(f"/api/members/{mid}/label", json={"label": "=HYPERLINK(1)"}, headers=H)
        csv_r = c.get("/api/alerts.csv?days=365")
        self.assertEqual(csv_r.status_code, 200)
        self.assertIn("attachment", csv_r.headers["content-disposition"])
        text = csv_r.content.decode("utf-8-sig")
        self.assertTrue(text.startswith("id,time,member"))
        self.assertNotIn(",=HYPERLINK", text)
        other = login(TestClient(dash.app), "other@example.com")
        self.assertEqual(other.get("/api/alerts.csv?days=365").content.decode("utf-8-sig").strip().count(chr(10)), 0)   # header row only
        self.assertEqual(other.get(f"/api/report?month={month}").json()["alerts"], 0)

    def test_logout(self):
        c = login(TestClient(dash.app), "demo@vocaguard.com")
        c.post("/api/logout", headers=H)
        self.assertEqual(c.get("/api/me").status_code, 401)

    def test_security_headers_and_spa(self):
        r = TestClient(dash.app).get("/healthz")
        self.assertIn("frame-ancestors 'none'", r.headers["content-security-policy"])
        self.assertEqual(TestClient(dash.app).get("/api/nope").status_code, 404)


if __name__ == "__main__":
    unittest.main(verbosity=1)
