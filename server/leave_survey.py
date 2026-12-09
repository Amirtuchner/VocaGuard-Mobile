"""'Why did you leave?' link for users who uninstall the app (2026-12-09).

Android tells an app nothing when it is uninstalled, so the server asks
afterwards instead. When a user's FCM token goes dead (notify_incoming.py at
call time, did_maintenance.py nightly) the existing one-time "call forwarding
may still be on, dial ##21#" SMS also links to the website's contact form in
its 'leaving' mode (vocaguard.com/?topic=leaving#contact: preselects "I stopped
using VocaGuard", emails support "VocaGuard leaving reason").

leave_survey only remembers that a number was sent the link, so nobody gets it
twice (once per number, ever).
"""
import re
import time

LEAVING_URL = "https://vocaguard.com/?topic=leaving#contact"

_IL_MOBILE = re.compile(r"^9725\d{8}$")


def ensure_table(conn):
    conn.execute("""
        CREATE TABLE IF NOT EXISTS leave_survey (
            id           INTEGER PRIMARY KEY AUTOINCREMENT,
            phone_number TEXT NOT NULL,
            token        TEXT UNIQUE,
            sent_at      REAL NOT NULL
        )
    """)


def new_link(conn, phone: str) -> str | None:
    """The leaving-reason link for this number, or None: not an Israeli mobile
    or already sent it once. Records the send; the caller commits."""
    digits = re.sub(r"[^0-9]", "", phone or "")
    if not _IL_MOBILE.match(digits):
        return None
    ensure_table(conn)
    if conn.execute("SELECT 1 FROM leave_survey WHERE phone_number=?", (phone,)).fetchone():
        return None
    conn.execute("INSERT INTO leave_survey (phone_number, sent_at) VALUES (?, ?)",
                 (phone, time.time()))
    return LEAVING_URL


def sms_body(link: str | None) -> str:
    """Hebrew (the users are Israeli; the website follows the phone's language)."""
    body = ("VocaGuard: נראה שהאפליקציה הוסרה מהטלפון, אבל ייתכן שהעברת השיחות "
            "עדיין פעילה. לביטול חייגו ##21# מהטלפון. אם אתם עדיין משתמשים "
            "ב-VocaGuard, פשוט פתחו את האפליקציה.")
    if link:
        body += f" נשמח לדעת למה עזבתם: {link}"
    return body
