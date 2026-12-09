"""'Why did you leave?' survey for users who uninstall the app (2026-12-09).

Android tells an app nothing when it is uninstalled, so the server asks
afterwards instead. When a user's FCM token goes dead (notify_incoming.py at
call time, did_maintenance.py nightly) the existing one-time "call forwarding
may still be on, dial ##21#" SMS also carries a one-time link to
https://api.vocaguard.com/why/<token>, served by token_server.py.

Answers go into deletion_feedback (source='uninstall'), the same table as the
in-app "Delete my account" reasons, with no phone number. leave_survey only
remembers that a number was sent a link (so nobody gets a second one); the
token is wiped when the form is answered.
"""
import html
import re
import secrets
import time

BASE_URL = "https://api.vocaguard.com/why/"
TOKEN_DAYS = 30            # a link stops working after this many days

# Same codes and wording as the app's delete dialog (SettingsScreen.leavingReasons,
# res/values*/strings.xml leave_*) and token_server.DELETION_REASONS.
REASON_CODES = ["no_ring", "audio", "no_scams", "price", "privacy", "battery",
                "switching", "other"]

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
    """One-time survey link for this number, or None: not an Israeli mobile
    (the page and SMS are built for them) or already sent a link once. The
    caller commits."""
    digits = re.sub(r"[^0-9]", "", phone or "")
    if not _IL_MOBILE.match(digits):
        return None
    ensure_table(conn)
    if conn.execute("SELECT 1 FROM leave_survey WHERE phone_number=?", (phone,)).fetchone():
        return None
    token = secrets.token_urlsafe(9)          # 12 URL-safe chars, ~72 bits
    conn.execute("INSERT INTO leave_survey (phone_number, token, sent_at) VALUES (?, ?, ?)",
                 (phone, token, time.time()))
    return BASE_URL + token


def sms_body(link: str | None) -> str:
    body = ("VocaGuard: it looks like the app was removed from your phone, but "
            "call forwarding may still be active. To cancel it, dial ##21# from "
            "your phone. If you still use VocaGuard, just open the app.")
    if link:
        body += f" Why did you leave? One quick question: {link}"
    return body


def lookup(conn, token: str):
    """(phone_number, sent_at) for a live token, else None."""
    if not token or not re.fullmatch(r"[A-Za-z0-9_-]{8,32}", token):
        return None
    ensure_table(conn)
    row = conn.execute("SELECT phone_number, sent_at FROM leave_survey WHERE token=?",
                       (token,)).fetchone()
    if not row or row[1] < time.time() - TOKEN_DAYS * 86400:
        return None
    return row


def consume(conn, token: str):
    """Answered: the link stops working. The caller commits."""
    conn.execute("UPDATE leave_survey SET token=NULL WHERE token=?", (token,))


# ---------------------------------------------------------------------------
# Page
# ---------------------------------------------------------------------------

_T = {
    "he": {
        "dir": "rtl", "name": "עברית",
        "title": "למה הסרת את VocaGuard?",
        "lead": "תשובה אחת קצרה תעזור לנו לשפר את האפליקציה. לא חובה.",
        "reasons": ["שיחות לא צלצלו או לא התחברו", "איכות שמע ירודה בשיחות",
                    "לא מגיעות אליי שיחות הונאה", "יקר מדי", "חששות לפרטיות",
                    "בעיות סוללה או טלפון", "עברתי לאפליקציה אחרת", "סיבה אחרת"],
        "note": "רוצה להוסיף משהו? (לא חובה)",
        "send": "שליחה",
        "fwd": "חשוב: אם הסרת את האפליקציה, ייתכן שהעברת השיחות עדיין פעילה. כדי לבטל, חייגו ##21# מהטלפון.",
        "thanks_t": "תודה!",
        "thanks": "התשובה התקבלה. תודה שניסית את VocaGuard.",
        "gone_t": "הקישור כבר לא פעיל",
        "gone": "ייתכן שכבר ענית, או שעבר יותר מחודש. תודה בכל מקרה!",
        "pick": "יש לבחור סיבה אחת.",
    },
    "en": {
        "dir": "ltr", "name": "English",
        "title": "Why did you remove VocaGuard?",
        "lead": "One quick answer helps us make the app better. It's optional.",
        "reasons": ["Calls didn't ring or didn't connect", "Poor call sound",
                    "I don't get scam calls", "Too expensive", "Privacy concerns",
                    "Battery or phone problems", "I'm using a different app",
                    "Something else"],
        "note": "Anything to add? (optional)",
        "send": "Send",
        "fwd": "Important: if you removed the app, call forwarding may still be on. To cancel it, dial ##21# from your phone.",
        "thanks_t": "Thank you!",
        "thanks": "Your answer was received. Thanks for trying VocaGuard.",
        "gone_t": "This link no longer works",
        "gone": "You may have answered already, or it's more than a month old. Thanks anyway!",
        "pick": "Please pick one reason.",
    },
    "ru": {
        "dir": "ltr", "name": "Русский",
        "title": "Почему вы удалили VocaGuard?",
        "lead": "Один короткий ответ поможет нам улучшить приложение. Это необязательно.",
        "reasons": ["Звонки не звонили или не соединялись", "Плохой звук в звонках",
                    "Мне не звонят мошенники", "Слишком дорого",
                    "Беспокоюсь о конфиденциальности", "Проблемы с батареей или телефоном",
                    "Перехожу на другое приложение", "Другое"],
        "note": "Хотите что-то добавить? (необязательно)",
        "send": "Отправить",
        "fwd": "Важно: если вы удалили приложение, переадресация звонков может быть ещё включена. Чтобы отменить её, наберите ##21# со своего телефона.",
        "thanks_t": "Спасибо!",
        "thanks": "Ответ получен. Спасибо, что попробовали VocaGuard.",
        "gone_t": "Ссылка больше не действует",
        "gone": "Возможно, вы уже ответили, или прошло больше месяца. Всё равно спасибо!",
        "pick": "Выберите одну причину.",
    },
    "ar": {
        "dir": "rtl", "name": "العربية",
        "title": "لماذا أزلت VocaGuard؟",
        "lead": "إجابة واحدة قصيرة تساعدنا على تحسين التطبيق. اختياري.",
        "reasons": ["المكالمات لم ترنّ أو لم تتصل", "جودة صوت ضعيفة",
                    "لا تصلني مكالمات احتيال", "مكلف جداً", "مخاوف بشأن الخصوصية",
                    "مشاكل في البطارية أو الهاتف", "انتقلت إلى تطبيق آخر", "سبب آخر"],
        "note": "هل تريد إضافة شيء؟ (اختياري)",
        "send": "إرسال",
        "fwd": "مهم: إذا أزلت التطبيق، فقد يكون تحويل المكالمات ما زال مفعّلاً. لإلغائه اطلب ##21# من هاتفك.",
        "thanks_t": "شكراً!",
        "thanks": "تم استلام إجابتك. شكراً لتجربتك VocaGuard.",
        "gone_t": "هذا الرابط لم يعد يعمل",
        "gone": "ربما أجبت من قبل، أو مضى أكثر من شهر. شكراً على أي حال!",
        "pick": "يرجى اختيار سبب واحد.",
    },
}


def pick_lang(query_lang: str, accept_language: str) -> str:
    if query_lang in _T:
        return query_lang
    for part in (accept_language or "").lower().split(","):
        code = part.split(";")[0].strip()[:2]
        if code == "iw":
            code = "he"
        if code in _T:
            return code
    return "he"


_CSS = """
:root{--bg:#f6f7f9;--card:#fff;--ink:#14181f;--muted:#5b6472;--line:#dde1e7;
--accent:#1f6feb;--accent-ink:#fff;--warn-bg:#fff6e0;--warn-ink:#6b4e00}
@media (prefers-color-scheme:dark){:root{--bg:#0f1216;--card:#181c22;--ink:#e8ebf0;
--muted:#9aa3b0;--line:#2a3039;--accent:#4c8dff;--accent-ink:#0b0d10;--warn-bg:#2b2410;--warn-ink:#f1d48a}}
*{box-sizing:border-box}
body{margin:0;background:var(--bg);color:var(--ink);font:16px/1.5 system-ui,-apple-system,"Segoe UI",Roboto,Arial,sans-serif}
main{max-width:520px;margin:0 auto;padding:24px 16px 40px}
.langs{display:flex;gap:12px;flex-wrap:wrap;font-size:14px;margin-bottom:16px}
.langs a{color:var(--muted);text-decoration:none}.langs a.on{color:var(--ink);font-weight:600}
.card{background:var(--card);border:1px solid var(--line);border-radius:14px;padding:20px}
h1{font-size:22px;line-height:1.3;margin:0 0 6px}
p{margin:0 0 16px;color:var(--muted)}
label.r{display:flex;gap:10px;align-items:center;padding:12px;border:1px solid var(--line);
border-radius:10px;margin-bottom:8px;cursor:pointer}
label.r input{width:20px;height:20px;margin:0;flex:none;accent-color:var(--accent)}
textarea{width:100%;min-height:80px;padding:10px;border:1px solid var(--line);border-radius:10px;
background:var(--card);color:var(--ink);font:inherit;resize:vertical}
.nl{display:block;margin:14px 0 6px;font-size:14px;color:var(--muted)}
button{margin-top:16px;width:100%;padding:14px;border:0;border-radius:10px;
background:var(--accent);color:var(--accent-ink);font-family:inherit;font-size:16px;font-weight:600;cursor:pointer}
.fwd{margin-top:16px;padding:12px;border-radius:10px;background:var(--warn-bg);color:var(--warn-ink);font-size:14px}
.err{color:#c62828;font-size:14px;margin:0 0 12px}
"""


def _page(lang: str, title: str, inner: str, token: str = "", show_langs: bool = True) -> str:
    t = _T[lang]
    langs = ""
    if show_langs and token:
        links = "".join(
            f'<a href="?lang={c}" class="{"on" if c == lang else ""}" lang="{c}">{v["name"]}</a>'
            for c, v in _T.items())
        langs = f'<nav class="langs">{links}</nav>'
    return (f'<!doctype html><html lang="{lang}" dir="{t["dir"]}"><head><meta charset="utf-8">'
            f'<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<meta name="robots" content="noindex">'
            f'<title>{html.escape(title)}</title><style>{_CSS}</style></head>'
            f'<body><main>{langs}<div class="card">{inner}</div></main></body></html>')


def form_page(lang: str, token: str, error: bool = False) -> str:
    t = _T[lang]
    opts = "".join(
        f'<label class="r"><input type="radio" name="reason" value="{code}">'
        f'<span>{html.escape(label)}</span></label>'
        for code, label in zip(REASON_CODES, t["reasons"]))
    err = f'<p class="err">{html.escape(t["pick"])}</p>' if error else ""
    inner = (f'<h1>{html.escape(t["title"])}</h1><p>{html.escape(t["lead"])}</p>{err}'
             f'<form method="post" action="/why/{token}?lang={lang}">{opts}'
             f'<label class="nl" for="note">{html.escape(t["note"])}</label>'
             f'<textarea id="note" name="note" maxlength="300"></textarea>'
             f'<button type="submit">{html.escape(t["send"])}</button></form>'
             f'<div class="fwd">{html.escape(t["fwd"])}</div>')
    return _page(lang, t["title"], inner, token)


def thanks_page(lang: str) -> str:
    t = _T[lang]
    inner = (f'<h1>{html.escape(t["thanks_t"])}</h1><p>{html.escape(t["thanks"])}</p>'
             f'<div class="fwd">{html.escape(t["fwd"])}</div>')
    return _page(lang, t["thanks_t"], inner, show_langs=False)


def gone_page(lang: str) -> str:
    t = _T[lang]
    inner = (f'<h1>{html.escape(t["gone_t"])}</h1><p>{html.escape(t["gone"])}</p>'
             f'<div class="fwd">{html.escape(t["fwd"])}</div>')
    return _page(lang, t["gone_t"], inner, show_langs=False)
