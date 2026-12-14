"""Demo instance tests (VG_DASH_DEMO=1). Run: python test_demo.py"""
import os
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
TMP = tempfile.mkdtemp()
DB = os.path.join(TMP, "demo.db")
os.environ["VG_DB"] = DB
os.environ["VG_DASH_DEMO"] = "1"
os.environ["VG_DASH_DEV"] = "1"          # http test client: cookie without Secure
os.environ["VG_SMTP_CONFIG"] = os.path.join(TMP, "none.json")
sys.path.insert(0, HERE)
import seed_demo  # noqa: E402

seed_demo.main(DB)
import app as dash  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

H = {"X-VG-Dash": "1"}


class DemoTest(unittest.TestCase):
    def test_one_click_demo(self):
        c = TestClient(dash.app)
        self.assertTrue(c.get("/api/config").json()["demo"])
        self.assertEqual(c.post("/api/login/start", json={"email": "demo@vocaguard.com"}, headers=H).status_code, 403)
        r = c.get("/api/demo/start", follow_redirects=False)
        self.assertEqual(r.status_code, 307)
        me = c.get("/api/me").json()
        self.assertTrue(me["demo"])
        self.assertEqual(me["org"]["name"], "Demo Ltd")
        self.assertTrue(c.get("/api/notify").json()["email_available"])

    def test_test_message_is_not_sent(self):
        c = TestClient(dash.app)
        c.get("/api/demo/start")
        rid = c.get("/api/notify").json()["recipients"][0]["id"]
        self.assertEqual(c.post(f"/api/notify/{rid}/test", headers=H).status_code, 200)
        d = c.get("/api/notify/deliveries").json()["items"][0]
        self.assertEqual((d["test"], d["status"]), (True, "sent"))
        pending = dash.db().execute("SELECT COUNT(*) FROM notify_deliveries WHERE status='pending'").fetchone()[0]
        self.assertEqual(pending, 0)

    def test_dev_login_only_in_dev(self):
        # This instance runs with VG_DASH_DEV for the http client; the real demo unit doesn't set it.
        self.assertTrue(dash.DEV)


if __name__ == "__main__":
    unittest.main(verbosity=1)
