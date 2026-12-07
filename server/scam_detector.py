#!/opt/vocaguard-venv/bin/python3
"""
VocaGuard server-side scam detector — Asterisk EAGI script (v3)

Changes over v2:
  - Whisper chunk reduced 3s → 2s (no Hebrew Vosk model exists; shorter chunks
    reduce worst-case Hebrew/Russian/Arabic detection latency from 6s to 4s)
  - Hebrew keyword table expanded: ביטוח לאומי, Israeli bank names,
    police/arrest phrases, OTP, power-of-attorney, remote-app-install
  - Confidence scoring changed from linear to sigmoid calibration:
      score=3 → 0.56,  score=5 → 0.70,  score=8 → 0.89,  score=12 → 0.98
  - Sliding 90s window: transcript text older than 90s no longer contributes
    to the score, so a long legitimate call after an early false keyword
    cannot accumulate to a false positive
"""
import sys, os, json, logging, audioop, math, time, re, sqlite3
from collections import deque

# Normalises text for whole-word keyword matching:
# replaces any non-alphanumeric/non-space char with a space (handles punctuation,
# Hebrew geresh/gershayim, ASCII quotes) so "ביטוח" never matches keyword "ביט".
_WORD_SEP = re.compile(r"[^\w\s]", re.UNICODE)

# Hebrew single-letter grammatical prefixes that attach directly to the
# following word without a space (ב=in/at, מ=from, ל=to, ה=the, ו=and,
# כ=as, ש=that, ד=of). A keyword may appear in speech as "מהבנק הפועלים"
# instead of "הבנק הפועלים" — the prefix-aware check handles this.
_HE_PREFIXES = "במלהוכשד"
import numpy as np
from vosk import Model, KaldiRecognizer
from faster_whisper import WhisperModel
import firebase_admin
from firebase_admin import credentials, messaging

MODEL_PATH_EN        = "/opt/vocaguard/model-en"
SERVICE_ACCOUNT      = "/opt/vocaguard/service-account.json"
DB_PATH              = "/opt/vocaguard/data/users.db"   # root:asterisk 0660 in a 2770 dir so AGI helpers (asterisk user) can write
SAMPLE_RATE          = 16000
WHISPER_CHUNK_BYTES  = 16000 * 2 * 2   # 2-second chunks (was 3 s)
# Raised 3 -> 5 and detect_scam now also requires >=2 DISTINCT keyword matches
# (see below). Rationale: a single mis-transcribed word used to clear the old
# threshold of 3 (one weight-3 keyword), which caused live false positives on
# imperfect speech-to-text (reported 2026-10-05: legit call flagged mid-call).
# Requiring corroborating signals makes a stray STT word unable to fire alone.
SCAM_SCORE_THRESHOLD = 5
WINDOW_SECONDS       = 90              # sliding window: only last 90 s counts

logging.basicConfig(
    filename="/var/log/vocaguard_agi.log",
    level=logging.INFO,
    format="%(asctime)s %(levelname)s %(message)s"
)
log = logging.getLogger("vocaguard")

# ---------------------------------------------------------------------------
# Confidence calibration
# ---------------------------------------------------------------------------

def score_to_confidence(score: int) -> float:
    """Sigmoid: score=3→0.56, score=5→0.70, score=8→0.89, score=12→0.98"""
    sigmoid = 1.0 / (1.0 + math.exp(-0.5 * (score - 5)))
    return round(min(0.99, 0.4 + 0.6 * sigmoid), 2)

# ---------------------------------------------------------------------------
# Keyword tables — (keyword, weight)
# weight 2 = high-signal (strongly correlated with scams)
# weight 1 = medium-signal (needs a partner keyword)
# ---------------------------------------------------------------------------

SCAM_KEYWORDS_EN = [
    ("arrest warrant", 2), ("federal investigation", 2), ("safe account", 2),
    ("do not tell anyone", 2), ("keep this confidential", 2),
    ("gift card", 2), ("wire transfer", 2), ("western union", 2),
    ("social security", 2), ("remote access", 2), ("anydesk", 2), ("teamviewer", 2),
    ("bitcoin", 2), ("crypto", 2), ("money mule", 2),
    ("from the irs", 2), ("from the irf", 2), ("calling from iraq", 2), ("from iraq you", 2), ("owe back taxes", 2), ("owe back", 2), ("back taxes", 2), ("irs", 1), ("irf", 1), ("irr", 1), ("iirrs", 1), ("tax", 1), ("legal action", 1), ("deportation", 1),
    ("virus", 1), ("microsoft", 1), ("computer infected", 1), ("tech support", 1),
    ("suspicious activity", 1), ("account frozen", 1), ("verify your account", 1),
    ("bank transfer", 1), ("account compromised", 1),
    ("you have won", 2), ("you've won", 2), ("you are a winner", 2), ("you won a prize", 2), ("you've earned", 2), ("earned a prize", 2), ("you earned", 2), ("claim your prize", 2), ("claim the prize", 2),
    # Bare money amounts demoted to weight 1: they appear constantly in legitimate
    # calls (salaries, prices, real-estate) — a 2026-07-27 false positive fired
    # "BANK_FRAUD" on a job interview because STT garbage contained "one hundred
    # thousand". Amounts only matter alongside a real scam-phrase partner.
    ("thousand euro", 1), ("million euro", 1), ("thousand euros", 1), ("million euros", 1), ("thousand dollars", 1), ("hundred thousand", 1),
    ("won", 1), ("lottery", 1), ("prize", 1), ("congratulations", 1), ("claim", 1), ("euro", 1), ("euros", 1), ("dollars", 1), ("dollar", 1),
    ("ssn", 1), ("suspended", 1),
    ("press 1", 1), ("press one", 1), ("do not hang up", 1),
    ("password", 1), ("click the link", 1),
    ("send money", 1), ("bail money", 1),
    ("package", 1), ("customs fee", 1), ("fedex", 1), ("dhl", 1), ("ups", 1),
    ("job offer", 1), ("work from home", 1), ("hiring", 1), ("training fee", 1),
    ("urgent", 1), ("immediately", 1), ("right now", 1), ("last chance", 1),
    ("fraud department", 1),
    # ── Investment / pig-butchering ──
    # weight=3: any single phrase alone clears the threshold of 3
    ("account manager", 3), ("personal trader", 3), ("fund your account", 3),
    ("withdraw your profits", 3), ("withdraw profits", 3), ("guaranteed returns", 3),
    ("vip trading", 3), ("trading account", 1), ("passive income", 1),
    ("grow your money", 1), ("trading", 1), ("invest", 1), ("profit", 1),
    ("deposit", 1), ("broker", 1), ("portfolio", 1),
    # STT-robust investment phrases (survive transcription garbling)
    ("arbitrage", 2), ("transfer funds", 2), ("lock in your position", 2),
    ("monthly returns", 2), ("doubled their capital", 2), ("double your capital", 2),
    ("exclusive opportunity", 1), ("window closes", 1), ("crypto arbitrage", 3),
    ("guaranteed monthly", 2), ("your position before", 1),
    # Natural-phrasing variants (2026-09-04): real callers use these; the list
    # previously only had e.g. "double your capital"/"guaranteed returns", so a
    # natural pitch ("cryptocurrency fund guarantees 40% return, double your
    # money") scored under threshold and was missed.
    ("cryptocurrency", 2), ("double your money", 2), ("guaranteed return", 3),
    ("guaranteed monthly return", 3), ("return every month", 2),
    ("returns every month", 2), ("risk-free", 2), ("risk free", 2),
    ("high returns", 1), ("percent return", 1),
    # Social-media ad investment scam (first-call, calm trust-building)
    ("investment opportunity", 2), ("facebook page", 2), ("instagram", 2),
    ("facebook ad", 2), ("social media", 1), ("financial consultant", 2),
    ("your capital", 2), ("capital is protected", 3), ("capital protected", 2),
    ("withdraw at any time", 2), ("withdraw whenever", 2),
    ("registered for", 1), ("you registered", 1), ("no pressure", 1),
    ("guaranteed profit", 3), ("managed account", 2), ("no risk", 1),
    ("personal advisor", 2), ("dedicated advisor", 2),
]

SCAM_KEYWORDS_HE = [
    # ══════════════════════════════════════════════════════════════════════════
    # HIGH-SIGNAL (weight=2) — strongly correlated with scams
    # ══════════════════════════════════════════════════════════════════════════

    # ── Arrest / legal threats ──
    ("צו מעצר", 2),              # arrest warrant
    ("צו עיכוב יציאה", 2),       # travel ban order
    ("תביעה משפטית", 2),         # lawsuit
    ("שבס", 2),                   # Israel Prison Service (שב"ס)
    ("צו בית משפט", 2),          # court order
    ("כתב אישום", 2),            # indictment
    ("הליך פלילי", 2),           # criminal proceedings

    # ── Social engineering / secrecy ──
    ("חשבון בטוח", 2),           # safe account
    ("אל תספר", 2),              # don't tell
    ("בסוד", 2),                  # in secret
    ("מחלקת הונאות", 2),         # fraud department
    ("אל תספר לאף אחד", 2),     # don't tell anyone
    ("שמור על סודיות", 2),       # keep it confidential
    ("אל תתקשר לבנק", 2),       # don't call the bank
    ("אל תתקשר למשטרה", 2),     # don't call the police
    ("חקירה חסויה", 2),          # confidential investigation
    ("לא לספר לבן זוג", 2),     # don't tell your spouse

    # ── Identity / OTP theft ──
    ("מספר תעודת זהות", 2),      # ID number
    ("קוד חד פעמי", 2),          # one-time code / OTP
    ("תן לי את הקוד", 2),       # give me the code
    ("שלח לי את הקוד", 2),      # send me the code

    # ── Remote access ──
    ("גישה מרחוק", 2), ("anydesk", 2), ("teamviewer", 2),
    ("הורד את האפליקציה", 2),    # install the app
    ("תן לי שליטה", 2),          # give me control
    ("שיתוף מסך", 2),            # screen sharing

    # ── Payment / gift cards ──
    ("כרטיס מתנה", 2),           # gift card
    ("העברה בנקאית", 2),         # bank transfer
    ("ביטקוין", 2), ("קריפטו", 2),
    ("גיפט קארד", 2),            # gift card (transliterated)
    ("קנה כרטיסי מתנה", 2),      # buy gift cards

    # ── National Insurance Institute (ביטוח לאומי) ──
    ("ביטוח לאומי", 2),
    ("המוסד לביטוח לאומי", 2),
    ("קצבת נכות", 2),            # disability benefit
    ("קצבת ילדים", 2),           # child allowance
    ("החזר כספי מביטוח לאומי", 2), # refund from NII
    ("עדכון פרטי ביטוח לאומי", 2), # update NII details
    ("זכאות לקצבה", 2),          # benefit eligibility
    # Caregiver-hours offer (HE twin of a real RU call, 2026-12-03). Weight 1:
    # families discuss these legitimately; "הסניף המרכזי" (caller's claim) +
    # ביטוח לאומי (2) + one more is what reaches 5.
    ("הסניף המרכזי", 1), ("מהסניף הראשי", 1), ("מטפלת", 1),
    ("תוספת שעות", 1), ("שעות נוספות למטפלת", 1), ("גמלת סיעוד", 1),
    # Fake EU-citizenship service (HE twin of a real RU call, 2026-12-03). Legit
    # passport lawyers say the weight-1 terms too; a Black-Friday discount or an
    # identity-"verification" demand is what reaches 5.
    ("אזרחות רומנית", 1), ("אזרחות אירופאית", 1), ("דרכון אירופאי", 1),
    ("צילום דרכון", 1), ("צילום של הדרכון", 1), ("כרטיס לקוח", 1),
    ("בלאק פריידי", 2), ("בלק פריידי", 2), ("אימות זהות", 2),

    # ── Account freeze / block ──
    ("הקפאת חשבון", 2),          # account freeze
    ("החשבון שלך נחסם", 2),      # your account was blocked
    ("פעילות חשודה בחשבון", 2),  # suspicious account activity

    # ── Power of attorney / financial fraud ──
    ("ייפוי כוח", 2),            # power of attorney

    # ── Investment / pig-butchering (weight=3 — single phrase clears threshold) ──
    ("תשואה מובטחת", 3),         # guaranteed returns
    ("רווחים מובטחים", 3),       # guaranteed profits
    ("הכפלת כסף", 3),            # doubling money
    ("השקעה ללא סיכון", 3),      # risk-free investment
    ("ההון שלך מוגן", 3),        # your capital is protected
    ("משיכת רווחים", 3),         # withdraw profits
    ("הפקדה ראשונית", 3),        # initial deposit
    ("ארביטראז' קריפטו", 3),     # crypto arbitrage
    ("רובוט מסחר", 3),           # trading robot
    ("קבוצת מסחר vip", 3),       # VIP trading group
    ("מנהל חשבון אישי", 3),      # personal account manager

    # ══════════════════════════════════════════════════════════════════════════
    # MEDIUM-SIGNAL (weight=1) — needs a partner keyword
    # ══════════════════════════════════════════════════════════════════════════

    # ── Urgency ──
    ("דחוף", 1), ("מיד", 1), ("עכשיו", 1), ("בדחיפות", 1),
    ("הזדמנות אחרונה", 1),       # last chance
    ("תוך 24 שעות", 1),          # within 24 hours
    ("חלון הזדמנויות", 1),       # window of opportunity
    ("לפני שיהיה מאוחר", 1),     # before it's too late
    ("הזמן אוזל", 1),            # time is running out

    # ── Account status ──
    ("חסום", 1), ("הוקפא", 1), ("מושעה", 1), ("חשבון מוקפא", 1),
    ("חשבון מושעה", 1),           # suspended account
    ("חשבון נחסם", 1),            # blocked account

    # ── Authentication / phishing ──
    ("קוד אימות", 1), ("קוד otp", 1), ("אימות", 1),
    ("אימות דו שלבי", 1),        # two-factor auth
    ("קישור", 1), ("לינק", 1),
    ("אפליקציה", 1),
    ("מסרון", 1),                 # SMS
    ("לחץ על הקישור", 1),        # click the link
    ("עדכן פרטים", 1),           # update details
    ("אמת את החשבון", 1),        # verify account

    # ── Payment methods (Israeli) ──
    ("העברת כסף", 1), ("ביט", 1), ("פייבוקס", 1), ("פרטי בנק", 1),
    ("פפר פיי", 1),               # Pepper Pay
    ("גוגל פיי", 1),             # Google Pay
    ("אפל פיי", 1),              # Apple Pay
    ("פייפאל", 1),                # PayPal
    ("העברה מיידית", 1),         # instant transfer
    ("מזומן", 1),                 # cash
    ("כרטיס נטען", 1),           # prepaid card

    # ── Israeli banks ──
    ("בנק הפועלים", 1), ("בנק לאומי", 1), ("דיסקונט", 1),
    ("מזרחי טפחות", 1), ("בנק הבינלאומי", 1), ("בנק ירושלים", 1),
    ("בנק מרכנתיל", 1), ("הבנק הדיגיטלי", 1), ("וואן זירו", 1),

    # ── Israeli credit companies ──
    ("ישראכרט", 1), ("כרטיס אשראי", 1),
    ("כאל", 1), ("מקס", 1),
    ("לאומי קארד", 1),            # Leumi Card
    ("פרימיום אקספרס", 1),       # Premium Express
    ("אמריקן אקספרס", 1),        # American Express

    # ── Tax authority (מס הכנסה) ──
    ("מס הכנסה", 1), ("רשות המסים", 1), ("חוב מס", 1), ("עיקול מס", 1),
    ("ביקורת מס", 1),             # tax audit
    ("דוח שנתי", 1),              # annual report
    ("החזר מס", 1),               # tax refund
    ("קנס מס", 1),                # tax penalty

    # ── Police / legal ──
    ("משטרה", 1), ("שוטר", 1),
    ("תיק פלילי", 1), ("הוצאה לפועל", 1), ("עיקול", 1), ("חקירה", 1),
    ("בית משפט", 1),              # court
    ("שופט", 1),                   # judge
    ("עורך דין", 1),              # lawyer (impersonation)
    ("פרקליטות", 1),              # prosecution
    ("תלונה במשטרה", 1),         # police complaint
    ("מעצר בית", 1),              # house arrest

    # ── Tech support ──
    ("וירוס", 1), ("תמיכה טכנית", 1),
    ("המחשב שלך נפרץ", 1),       # your computer was hacked
    ("זוהתה פריצה", 1),          # breach detected
    ("חשבון נפרץ", 1),           # hacked account

    # ── Lottery / prizes ──
    ("זכית", 1), ("הגרלה", 1), ("זכייה", 1), ("מזל טוב", 1),
    ("פרס", 1),                    # prize
    ("זכית בהגרלה", 1),          # you won the lottery
    ("מימוש זכייה", 1),           # redeem winnings
    ("דמי שחרור פרס", 1),        # prize release fee

    # ── Robocall ──
    ("לחץ אחת", 1), ("הודעה מוקלטת", 1), ("הודעה אוטומטית", 1),
    ("לחץ 1", 1),                 # press 1

    # ── Delivery ──
    ("חבילה", 1), ("אגרת מכס", 1),
    ("חבילה עצורה", 1),           # package held
    ("משלוח ממתין", 1),           # delivery pending
    ("דמי שחרור", 1),             # release fee
    ("דואר ישראל", 1),            # Israel Post (impersonation)
    ("תשלום מכס", 1),             # customs payment

    # ── Job scam ──
    ("הצעת עבודה", 1), ("עמלה", 1),
    ("עבודה מהבית", 1),           # work from home
    ("הכנסה יומית מובטחת", 1),   # guaranteed daily income
    ("לא נדרש ניסיון", 1),       # no experience needed
    ("דמי הרשמה", 1),             # registration fee
    ("עמלת עיבוד", 1),            # processing fee
    ("שכר גבוה מיידי", 1),       # high immediate salary

    # ── Romance ──
    ("שלח לי כסף", 1),           # send me money
    ("צריך כסף דחוף", 1),        # need money urgently
    ("תקוע בחו\"ל", 1),          # stuck abroad

    # ── Donation fraud ──
    ("תרומה", 1), ("תעודת זהות", 1),
    ("עמותה", 1),                  # nonprofit
    ("לתרום עכשיו", 1),           # donate now
    ("קרן סיוע", 1),              # relief fund

    # ── Investment (medium-signal) ──
    ("השקעה", 1), ("מסחר", 1), ("בורסה", 1), ("הפקדה", 1),
    ("תשואה", 1), ("ברוקר", 1),
    ("פורקס", 1),                  # forex
    ("מנהל חשבון", 1),            # account manager
    ("יועץ השקעות", 1),           # investment advisor
    ("יועץ פיננסי", 1),           # financial advisor
    ("פלטפורמת מסחר", 1),        # trading platform
    ("הכנסה פסיבית", 1),          # passive income
    ("חופש כלכלי", 1),            # financial freedom
    ("תיק השקעות", 1),            # investment portfolio
    ("קבוצת סיגנלים", 1),        # signals group
    ("אות מסחר", 1),              # trading signal
    ("בורסת ישראל", 1),           # Tel Aviv Stock Exchange
    ("מניות", 1),                  # stocks
    ("אופציות", 1),               # options
    ("נדלן", 1),                   # real estate (scam investments)
    ("תשואה חודשית", 1),         # monthly returns
    ("הפקדה מינימלית", 1),       # minimum deposit
    ("פתיחת חשבון מסחר", 1),     # open trading account
    ("מטבעות דיגיטליים", 1),     # digital coins
    ("ארנק קריפטו", 1),          # crypto wallet
    ("NFT", 1), ("טוקן", 1),     # token
    ("בלוקצ'יין", 1),            # blockchain

    # ── Personal details (generic) ──
    ("פרטים אישיים", 1),
    ("חתימה", 1),
    ("מספר כרטיס אשראי", 1),     # credit card number
    ("תאריך תפוגה", 1),          # expiry date
    ("שלוש ספרות בגב", 1),       # CVV
    ("סיסמה", 1),                  # password
]

SCAM_KEYWORDS_RU = [
    # --- Israel-targeting RU scams, mined from real calls 2026-10-29 ---
    ("вернуть деньги", 2), ("вернуть вам деньги", 2),
    ("возврат подоходного налога", 2), ("возврат налога", 2),
    ("накладная", 2), ("код получения", 2),
    ("скину ссылку", 2), ("скину вам ссылку", 2), ("перейдите по ссылке", 2),
    ("введите пароль", 2), ("поменяем пароль", 2),
    ("доступ к аккаунт", 2), ("арендовала ваш аккаунт", 2), ("арендовали ваш аккаунт", 2),
    ("криптоэволюционн", 2), ("государственный проект", 2), ("бонус в размере", 2),
    ("акций и валют", 2), ("торгуете на бирже", 2),
    ("торговый счет", 1), ("торговый счёт", 1), ("биржев", 1), ("биржа", 1),
    ("вас обманули", 1), ("регуляц", 1),
    ("посылк", 1), ("почтовое отделение", 1), ("сортировочн", 1),
    ("личный кабинет", 1), ("шаблонный", 1), ("пассивный доход", 1),
    ("подписать договор", 1), ("комиссионн", 1), ("выплат", 1),
    ("есть телеграм", 1), ("переверните", 1), ("продиктуйте", 1), ("продиктует", 1),
    ("ордер на арест", 2), ("федеральное расследование", 2), ("безопасный счет", 2),
    ("никому не говорите", 2), ("конфиденциально", 2),
    ("подарочная карта", 2), ("банковский перевод", 2), ("биткоин", 2),
    ("криптовалюта", 2), ("удаленный доступ", 2), ("anydesk", 2), ("teamviewer", 2),
    ("снилс", 2), ("паспортные данные", 2),
    # --- Bituach Leumi caregiver-hours offer (real call 2026-12-03): "Центральное
    # отделение Битуах Леуми, по поводу вашей метапелет… дополнительные 6 часов…
    # деньгами или часами… доверенное лицо — сын, дочь?" Whisper garbles the name
    # ("Битвы Охлеумии"). Family talk ("Битуах Леуми дал метапелет доп. часы" =
    # 2+1+1) stays under 5; the caller's "central branch" claim tips it over.
    ("битуах", 2), ("охлеуми", 2), ("национальн страхован", 2),
    ("центральн отделени", 1), ("метапелет", 1), ("дополнительн час", 1),
    ("доверенн лиц", 2),
    # --- Fake EU-citizenship service (real call 2026-12-03): "оформление гражданства
    # Румынии… черная пятница, минус …% от стоимости… пришлите копию паспорта…
    # верификация личности… по видеосвязи". Legit EU-passport lawyers (a real
    # industry in Israel) also say citizenship + passport copy, so those are weight
    # 1 and only a sales discount / ID-"verification" demand reaches 5.
    ("оформлени гражданств", 1), ("гражданств румын", 1), ("гражданств болгари", 1),
    ("гражданств европейск", 1), ("гражданств евросоюз", 1), ("паспорт ес", 1),
    ("копи паспорт", 1), ("карточк клиент", 1),
    ("черн пятниц", 2), ("верификац личност", 2),
    ("срочно", 1), ("немедленно", 1), ("прямо сейчас", 1),
    ("заблокирован", 1), ("заморожен", 1), ("приостановлен", 1),
    ("код подтверждения", 1), ("подтвердить", 1), ("верифицировать", 1),
    ("перевод денег", 1), ("налоговая служба", 1), ("налоговый долг", 1), ("фнс", 1),
    ("уголовное дело", 1), ("расследование", 1),
    ("вирус", 1), ("техподдержка", 1),
    ("выиграли", 1), ("лотерея", 1), ("приз", 1),
    ("паспорт", 1), ("инн", 1),
]

SCAM_KEYWORDS_AR = [
    ("أمر اعتقال", 2), ("تحقيق فيدرالي", 2), ("حساب آمن", 2),
    ("لا تخبر أحدا", 2), ("سري للغاية", 2), ("قسم الاحتيال", 2),
    ("بطاقة هدية", 2), ("تحويل بنكي", 2), ("بيتكوين", 2), ("عملة مشفرة", 2),
    ("وصول عن بعد", 2), ("anydesk", 2), ("teamviewer", 2),
    ("عاجل", 1), ("فورا", 1), ("الآن فورا", 1),
    ("محظور", 1), ("مجمد", 1), ("معلق", 1),
    ("رمز التحقق", 1), ("التحقق", 1), ("تأكيد الهوية", 1),
    ("تحويل مالي", 1), ("حوالة مالية", 1),
    ("مصلحة الضرائب", 1), ("دين ضريبي", 1),
    ("قضية جنائية", 1), ("تحقيق جنائي", 1),
    ("فيروس", 1), ("دعم فني", 1),
    ("فزت", 1), ("جائزة", 1), ("يانصيب", 1),
    ("رقم الهوية", 1), ("بطاقة هوية", 1),
]

ALL_KEYWORD_TABLES = [SCAM_KEYWORDS_EN, SCAM_KEYWORDS_HE, SCAM_KEYWORDS_RU, SCAM_KEYWORDS_AR]

# ---------------------------------------------------------------------------
# Scam type classification
# ---------------------------------------------------------------------------

_TYPE_SIGNALS = [
    ("IRS_SCAM", [
        "irs", "tax", "arrest warrant", "federal investigation",
        "מס הכנסה", "רשות המסים", "צו מעצר", "חקירה", "ביטוח לאומי", "המוסד לביטוח לאומי",
        "חוב מס", "ביקורת מס", "החזר מס", "קנס מס", "קצבת נכות", "קצבת ילדים",
        "זכאות לקצבה", "החזר כספי מביטוח לאומי", "עדכון פרטי ביטוח לאומי",
        "налоговая служба", "налоговый долг", "ордер на арест",
        "مصلحة الضرائب", "دين ضريبي", "أمر اعتقال",
    ]),
    ("TECH_SUPPORT", [
        "virus", "microsoft", "tech support", "remote access", "anydesk", "teamviewer",
        "computer infected",
        "וירוס", "גישה מרחוק", "תמיכה טכנית", "הורד את האפליקציה", "אפליקציה",
        "המחשב שלך נפרץ", "זוהתה פריצה", "חשבון נפרץ", "שיתוף מסך",
        "תן לי שליטה",
        "вирус", "удаленный доступ", "техподдержка",
        "فيروس", "وصول عن بعد", "دعم فني",
    ]),
    ("BANK_FRAUD", [
        "bank transfer", "account frozen", "safe account", "suspicious activity",
        "העברה בנקאית", "חשבון מוקפא", "חשבון בטוח", "הקפאת חשבון",
        "בנק הפועלים", "בנק לאומי", "דיסקונט", "מזרחי טפחות",
        "בנק הבינלאומי", "בנק ירושלים", "הבנק הדיגיטלי", "וואן זירו",
        "ישראכרט", "כאל", "מקס", "לאומי קארד",
        "פעילות חשודה בחשבון", "החשבון שלך נחסם", "מחלקת הונאות",
        "כרטיס אשראי", "מספר כרטיס אשראי",
        "банковский перевод", "безопасный счет",
        "تحويل بنكي", "حساب آمن",
    ]),
    ("SOCIAL_SECURITY", [
        "social security", "ssn",
        "תעודת זהות", "מספר תעודת זהות", "ביטוח לאומי", "קצבת נכות",
        "קצבת ילדים", "זכאות לקצבה",
        "снилс", "паспортные данные", "битуах", "охлеуми", "национальн", "метапелет",
        "رقم الهوية", "بطاقة هوية",
    ]),
    ("LOTTERY_PRIZE", [
        "lottery", "prize", "won", "congratulations",
        "הגרלה", "זכייה", "זכית", "פרס", "זכית בהגרלה", "מימוש זכייה",
        "דמי שחרור פרס",
        "лотерея", "выиграли", "приз",
        "يانصيب", "فزت", "جائزة",
    ]),
    ("ROBOCALL", [
        "press 1", "press one", "do not hang up",
        "לחץ אחת", "לחץ 1", "הודעה מוקלטת", "הודעה אוטומטית",
    ]),
    ("PHISHING", [
        "password", "verify your account", "account compromised", "click the link",
        "קוד אימות", "אימות", "קוד חד פעמי", "קוד otp", "קישור", "לינק",
        "לחץ על הקישור", "עדכן פרטים", "אמת את החשבון",
        "תן לי את הקוד", "שלח לי את הקוד", "סיסמה",
        "שלוש ספרות בגב", "תאריך תפוגה",
        # fake EU-citizenship service harvesting passport copies
        "צילום דרכון", "אימות זהות", "אזרחות רומנית", "אזרחות אירופאית",
        "копи паспорт", "верификац личност", "оформлени гражданств", "гражданств румын",
        "код подтверждения", "подтвердить",
        "رمز التحقق", "التحقق",
    ]),
    ("ARREST_SCAM", [
        "שבס", "צו עיכוב יציאה", "תביעה משפטית", "ייפוי כוח",
        "צו מעצר", "צו בית משפט", "כתב אישום", "הליך פלילי",
        "תיק פלילי", "מעצר בית", "פרקליטות",
        "arrest warrant", "federal investigation",
    ]),
    ("DELIVERY_SCAM", [
        "package", "customs fee", "fedex", "dhl", "ups",
        "חבילה", "אגרת מכס", "חבילה עצורה", "משלוח ממתין",
        "דמי שחרור", "דואר ישראל", "תשלום מכס",
    ]),
    ("JOB_SCAM", [
        "job offer", "work from home", "training fee", "money mule",
        "הצעת עבודה", "עמלה", "עבודה מהבית", "הכנסה יומית מובטחת",
        "לא נדרש ניסיון", "דמי הרשמה", "עמלת עיבוד", "שכר גבוה מיידי",
    ]),
    ("DONATION_FRAUD", [
        "donation", "donate",
        "תרומה", "עמותה", "לתרום עכשיו", "קרן סיוע",
    ]),
    ("INVESTMENT_SCAM", [
        "invest", "investment", "trading", "stock market", "deposit",
        "guaranteed return", "guaranteed profit", "high return",
        "minimum deposit", "bitcoin", "crypto", "forex", "broker",
        "financial advisor", "portfolio", "roi", "returns",
        "eurotrade", "capital",
        # Hallmark pitch phrases Vosk transcribes reliably even when it garbles the
        # cleaner keywords above (e.g. it hears "forty percent per month / risk free /
        # double your money" but misses "crypto investment fund / trading / guaranteed
        # returns"). Without these the type fell through to UNKNOWN on early partials.
        "risk free", "risk-free", "risk free profit", "double your money",
        "per month", "percent per month", "wallet address",
        "bitcoin wallet", "initial deposit", "passive income", "financial freedom",
        "השקעה", "מסחר", "בורסה", "הפקדה", "תשואה", "ברוקר",
        "תשואה מובטחת", "רווחים מובטחים", "הכפלת כסף", "פורקס",
        "מנהל חשבון", "רובוט מסחר", "משיכת רווחים", "הפקדה ראשונית",
        "ארביטראז' קריפטו", "קבוצת מסחר vip", "יועץ השקעות", "יועץ פיננסי",
        "הכנסה פסיבית", "חופש כלכלי", "תיק השקעות", "פלטפורמת מסחר",
        "קבוצת סיגנלים", "אות מסחר", "בורסת ישראל", "מניות", "אופציות",
        "השקעה ללא סיכון", "ההון שלך מוגן", "מנהל חשבון אישי",
        "תשואה חודשית", "הפקדה מינימלית", "פתיחת חשבון מסחר",
        "מטבעות דיגיטליים", "ארנק קריפטו", "טוקן", "בלוקצ'יין",
    ]),
    ("ROMANCE_SCAM", [
        "send me money", "western union", "moneygram", "gift card",
        "i love you", "stranded", "need money",
        "שלח לי כסף", "צריך כסף דחוף", "תקוע בחו\"ל",
    ]),
    ("INSURANCE", [
        "insurance claim", "insurance policy", "extended warranty",
        "car warranty", "health insurance",
    ]),
    ("SOCIAL_ENGINEERING", [
        "transfer money", "wire transfer", "act now", "urgent matter",
        "חשבון בטוח", "אל תספר לאף אחד", "שמור על סודיות",
        "אל תתקשר לבנק", "אל תתקשר למשטרה", "חקירה חסויה",
        "לא לספר לבן זוג", "העבר את הכסף", "אנחנו מגנים עליך",
    ]),
]

def classify_scam_type(matched_keywords: list, transcript: str = "") -> str:
    # Check both matched keyword names AND transcript text for type signals
    # Relative-in-distress scam: checked first, otherwise "כרטיס אשראי" in the
    # transcript would label it BANK_FRAUD. SOCIAL_ENGINEERING because every
    # shipped app build knows that type (an unknown one degrades to nothing).
    if detect_family_emergency(" ".join(matched_keywords) + " " + transcript)[0]:
        return "SOCIAL_ENGINEERING"
    joined = (" ".join(matched_keywords) + " " + transcript).lower()
    for scam_type, signals in _TYPE_SIGNALS:
        if any(sig in joined for sig in signals):
            return scam_type
    return "UNKNOWN"


# ---------------------------------------------------------------------------
# Detection — sliding window
# ---------------------------------------------------------------------------


# Normalize common STT misrecognitions of known scam terms before keyword matching.
_IRS_VARIANTS = re.compile(r'(irf|irr|nirs|iirrs|nirrs)', re.IGNORECASE)
_IRS_CONTEXT  = re.compile(r'(calling from|from the|from) (iraq|iraqi|iran|irak)', re.IGNORECASE)

def _normalize_stt(text: str) -> str:
    text = _IRS_VARIANTS.sub('irs', text)
    text = _IRS_CONTEXT.sub(lambda m: m.group(1) + ' the irs', text)
    return text

_ru_regex_cache: dict = {}


def _ru_regex(kw_s: str):
    """Russian phrase of word STEMS: each word matches as a word prefix and one
    extra word may sit between consecutive words, so "доверенн лиц" matches
    "доверенного лица" and "дополнительн час" matches "дополнительное 6 часов".
    (Before 2026-12-03 only the first word was a stem and the rest had to follow
    verbatim.) Same rule as the app's keywordRegex()."""
    rx = _ru_regex_cache.get(kw_s)
    if rx is None:
        words = kw_s.replace("ё", "е").split()
        rx = re.compile(r"(?<!\w)" + r"\s+(?:\w+\s+)?".join(re.escape(w) + r"\w*" for w in words))
        _ru_regex_cache[kw_s] = rx
    return rx


def detect_scam(window_text: str):
    """
    Scan window_text against all keyword tables.
    Returns (is_scam, matched_keywords, score).

    All three conditions must hold to fire (tightened 2026-10-05 to eliminate
    live false positives from imperfect speech-to-text):
      1. Total weighted score >= SCAM_SCORE_THRESHOLD (5)
      2. At least one HIGH-SIGNAL keyword (weight >= 2) present
      3. At least TWO DISTINCT keywords matched — a single stray STT word can no
         longer trigger an alert on its own.

    Matching is whole-word: punctuation/gershayim are normalised to spaces so
    that e.g. "ביט" (payment app) does not match inside "ביטוח לאומי".
    """
    # Normalise: punctuation → space, pad with spaces for boundary matching
    window_text = _normalize_stt(window_text)
    normed_text = " " + _WORD_SEP.sub(" ", window_text.lower()).replace("ё", "е") + " "
    score = 0
    matched = []
    has_high_signal = False
    for table in ALL_KEYWORD_TABLES:
        is_ru = table is SCAM_KEYWORDS_RU
        for kw, weight in table:
            kw_s = _WORD_SEP.sub(" ", kw.lower()).strip()  # normalised keyword, no padding
            # Russian is heavily inflected (suffixes) -> match on word-
            # prefix so a stem like "биржев" matches "биржевой". Hebrew/
            # English stay whole-word to avoid false sub-word matches.
            found = bool(_ru_regex(kw_s).search(normed_text)) if is_ru else (f" {kw_s} " in normed_text)
            # Hebrew prefix match: keyword may be preceded by a single
            # grammatical prefix letter (מבנק הפועלים, לביטוח לאומי, etc.)
            if not found:
                for pfx in _HE_PREFIXES:
                    if f" {pfx}{kw_s} " in normed_text:
                        found = True
                        break
            if found and kw not in matched:
                score += weight
                matched.append(kw)
                if weight >= 2:
                    has_high_signal = True
    if score >= SCAM_SCORE_THRESHOLD and has_high_signal and len(matched) >= 2:
        return True, matched[:5], score
    return False, [], 0


# ---------------------------------------------------------------------------
# Social Engineering signal tables
# weight 2 = strong manipulation tactic
# weight 1 = soft signal (needs partner signals to fire)
# Each category is counted ONCE even if multiple phrases match.
# ---------------------------------------------------------------------------

# Tightened 2026-10-05 (user wants no false positives). SE-only now needs 3
# distinct strong manipulation categories (6) instead of 2 (4); combo needs a
# genuine keyword hit (>=3) alongside solid SE signal (>=4) rather than one each.
SE_SCORE_THRESHOLD = 6   # SE-only fire threshold
SE_COMBO_KW        = 3   # keyword score required for combo mode
SE_COMBO_SE        = 4   # SE score required for combo mode

SE_PATTERNS = {
    # weight=2: strong manipulation
    "false_scarcity": (2, [
        "only two spots", "only three spots", "only one spot", "last spot",
        "limited spots", "closing registration", "closes next week",
        "closes this friday", "closes in 48 hours", "closes today",
        "window closes", "fully booked", "institutional investors only",
        "switching to institutional", "going public", "last chance to join",
        "registration closes", "spots are limited",
    ]),
    "isolation_secrecy": (2, [
        "private group", "invite only", "closed group", "invitation only",
        "just between us", "only telling a few", "selected investors",
        "closed trading group", "vip group", "exclusive group",
        "by referral only", "members only", "not open to public",
        "referral only", "not available to public",
    ]),
    "fomo_pressure": (2, [
        "don t miss this", "don t want you to miss", "i don t want you to miss",
        "before it s too late", "don t be left out", "this opportunity won t last",
        "you will regret", "you ll regret", "missing out",
        "last opportunity", "once in a lifetime", "never see this again",
        "don t miss", "you don t want to miss",
    ]),
    # weight=1: soft signals
    "rapport_building": (1, [
        "since we re talking", "since you picked up", "i care about you",
        "i want to help you", "i trust you", "i feel i can trust you",
        "we ve been talking", "mutual friend", "thought of you",
        "good to talk to you", "i like talking to you",
    ]),
    "social_proof": (1, [
        "my sister", "my cousin", "my uncle", "all of them made",
        "everyone in the group", "other members", "withdrawal screenshots",
        "whatsapp group", "telegram group", "all my friends",
        "people in my group", "group members",
    ]),
    "fake_authority": (1, [
        "certified financial", "licensed broker", "hedge fund",
        "cayman islands", "fully audited", "senior broker",
        "quantitative trading", "proprietary algorithm", "registered in",
        "years of experience", "financial consultant", "investment firm",
        "financial analyst", "institutional grade",
    ]),
    "proof_claims": (1, [
        "i can show you", "withdrawal receipt", "i withdrew",
        "proof of payment", "my withdrawal", "show you the screenshot",
        "see the results", "see my balance", "i can send you proof",
    ]),
    "risk_minimization": (1, [
        "fully protected", "completely safe", "zero risk", "no risk",
        "capital is protected", "i was skeptical too", "completely passive",
        "all you do is deposit", "handles everything", "he does the trading",
        "i didn t believe it", "i tested it first", "nothing to lose",
        "your money is safe",
    ]),
    "passive_income_framing": (1, [
        "passive income", "watch it grow", "all you do is",
        "sit back and", "money works for you", "earn while you sleep",
        "you don t have to do anything", "they handle everything",
    ]),
}


def score_social_engineering(text: str):
    normed = " " + _WORD_SEP.sub(" ", text.lower()) + " "
    se_score = 0
    se_signals = []
    for category, (weight, phrases) in SE_PATTERNS.items():
        for phrase in phrases:
            p_normed = _WORD_SEP.sub(" ", phrase.lower()).strip()
            if f" {p_normed} " in normed:
                se_score += weight
                se_signals.append(phrase)
                break  # count each category only once
    return se_score, se_signals


# ---------------------------------------------------------------------------
# "Relative in distress" scam (added 2026-12-03 after a missed real-world script):
#   "Your daughter called me, she's stuck in Guatemala with no money, you must
#    transfer to her -> give me your card number / expiry / 3 digits."
# No single phrase is suspicious, so the keyword tables never reach threshold.
# Fires only on the CONJUNCTION of a relative + money distress + a money ask
# (transfer/send, or card-detail harvesting). Card details alone never fire
# (Israelis read card details over the phone to legit businesses all the time).
# Hebrew/English phrases are whole-word with Hebrew one-letter prefixes allowed
# ("שתעביר לה", "בבית חולים"); Russian phrases are stems (prefix match).
# ---------------------------------------------------------------------------

_FAMILY_RELATIVE = [
    # he — third party talking about the victim's relative
    "הבת שלך", "הבן שלך", "הנכד שלך", "הנכדה שלך", "הבת שלכם", "הבן שלכם",
    "הנכד שלכם", "הנכדה שלכם", "בתך", "בנך", "נכדך", "נכדתך",
    # he — impersonating the relative
    "סבתא זה אני", "סבא זה אני", "אמא זה אני", "אבא זה אני",
    # en
    "your daughter", "your son", "your grandson", "your granddaughter",
    "your grandchild", "grandma it s me", "grandpa it s me", "mom it s me",
    "dad it s me", "it s your grandson", "it s your granddaughter",
]
_FAMILY_RELATIVE_RU = [
    "ваша дочь", "ваша дочка", "вашей дочер", "ваш сын", "вашего сын",
    "ваш внук", "вашего внук", "ваша внучк", "вашей внучк",
    "бабушка это я", "дедушка это я", "мама это я", "папа это я",
]
_FAMILY_DISTRESS = [
    # he — money/serious trouble (bare "תקועה" is NOT here: "stuck in traffic")
    "בלי כסף", "אין לה כסף", "אין לו כסף", "בלי שקל", "אין לה שקל", "אין לו שקל",
    "תקוע בחו ל", "תקועה בחו ל", "תקועים בחו ל", "נתקע בחו ל", "נתקעה בחו ל",
    "נעצר", "נעצרה", "עצרו אותו", "עצרו אותה", "במעצר", "ערבות",
    "תאונה", "עשה תאונה", "עשתה תאונה", "בית חולים", "בית החולים",
    "גנבו לה", "גנבו לו", "שדדו אותה", "שדדו אותו",
    "איבדה את הארנק", "איבד את הארנק", "בצרות", "בצרה",
    # NOT "צריכה כסף"/"needs money": "your daughter needs money for the class
    # trip, transfer to me" is a legit class-parent message.
    # en
    "stranded", "no money", "without money", "in jail", "arrested", "bail",
    "accident", "in the hospital", "in hospital", "lost her wallet",
    "lost his wallet", "lost my wallet", "got robbed", "was robbed",
    "in trouble", "stuck abroad",
]
_FAMILY_DISTRESS_RU = [
    "без денег", "застрял", "застряла", "авари", "арестов", "задержа",
    "в больниц", "залог", "в беде", "попал в беду", "попала в беду",
    "украли", "ограбил",
]
_FAMILY_MONEY_ASK = [
    # he
    "תעביר לה", "תעביר לו", "תעביר לי", "תעבירי לה", "תעבירי לו", "תעבירי לי",
    "תעבירו לה", "תעבירו לו", "להעביר לה", "להעביר לו", "להעביר לי",
    "תעביר כסף", "להעביר כסף", "תשלח לה", "תשלח לו", "תשלחי לה", "תשלחי לו",
    "תשלח כסף", "לשלוח כסף", "לשלוח לה", "לשלוח לו", "העברה בנקאית",
    "ווסטרן יוניון", "כרטיס אשראי", "כרטיס האשראי", "הכרטיס אשראי",
    # en
    "send money", "send her", "send him", "wire", "transfer", "western union",
    "moneygram", "gift card", "credit card", "card number", "pay for",
]
_FAMILY_MONEY_ASK_RU = [
    "переведи", "перевест", "перевод", "отправь", "пришли", "скинь",
    "номер карт", "кредитн", "вестерн юнион",
]
_CARD_NUMBER = [
    "מספר הכרטיס", "מספר כרטיס", "מספר האשראי", "פרטי האשראי", "פרטי הכרטיס",
    "card number",
]
_CARD_NUMBER_RU = ["номер карт", "номер вашей карт"]
_CARD_EXPIRY = ["תוקף", "תאריך תפוגה", "תאריך התפוגה", "expiry", "expiration",
                "срок действия"]
_CARD_CVV = ["שלוש ספרות", "3 ספרות", "שלושת הספרות", "ספרות בגב", "cvv", "cvc",
             "security code", "три цифры"]


def _norm_phrase(p: str) -> str:
    return " ".join(_WORD_SEP.sub(" ", p.lower()).split())


def _first_hit(normed: str, phrases, stem: bool = False):
    """First phrase found in normed (' '-padded, single-spaced). Whole-word with an
    optional Hebrew one-letter prefix; stem=True matches word-prefix (Russian)."""
    for p in phrases:
        ps = _norm_phrase(p)
        if not ps:
            continue
        if stem:
            if f" {ps}" in normed:
                return p
            continue
        if f" {ps} " in normed:
            return p
        if any(f" {pfx}{ps} " in normed for pfx in _HE_PREFIXES):
            return p
    return None


def detect_family_emergency(window_text: str):
    """Returns (is_scam, signals)."""
    normed = " " + " ".join(_WORD_SEP.sub(" ", _normalize_stt(window_text).lower()).split()) + " "
    rel = _first_hit(normed, _FAMILY_RELATIVE) or _first_hit(normed, _FAMILY_RELATIVE_RU, stem=True)
    if not rel:
        return False, []
    distress = _first_hit(normed, _FAMILY_DISTRESS) or _first_hit(normed, _FAMILY_DISTRESS_RU, stem=True)
    ask = _first_hit(normed, _FAMILY_MONEY_ASK) or _first_hit(normed, _FAMILY_MONEY_ASK_RU, stem=True)
    card = _first_hit(normed, _CARD_NUMBER) or _first_hit(normed, _CARD_NUMBER_RU, stem=True)
    card_extra = _first_hit(normed, _CARD_EXPIRY) or _first_hit(normed, _CARD_CVV)
    harvest = bool(card and card_extra)
    # Distress is always required: "your son's school trip — card number and
    # expiry please" is a legit call shape; harvesting only stands in for the ask.
    if distress and (ask or harvest):
        signals = [s for s in (rel, distress, ask, card, card_extra) if s]
        return True, list(dict.fromkeys(signals))
    return False, []


def detect_scam_combined(window_text: str):
    is_scam_kw, kw_signals, kw_score = detect_scam(window_text)
    se_score, se_signals             = score_social_engineering(window_text)
    all_signals = kw_signals + se_signals
    total_score = kw_score + se_score

    if is_scam_kw:
        return True, all_signals, total_score, "keyword"
    fam, fam_signals = detect_family_emergency(window_text)
    if fam:
        return True, fam_signals, max(total_score, SCAM_SCORE_THRESHOLD + 3), "family_emergency"
    if se_score >= SE_SCORE_THRESHOLD:
        return True, all_signals, total_score, "social_engineering"
    if kw_score >= SE_COMBO_KW and se_score >= SE_COMBO_SE:
        return True, all_signals, total_score, "combo"
    return False, [], 0, None

# ---------------------------------------------------------------------------
# Firebase
# ---------------------------------------------------------------------------

try:
    cred = credentials.Certificate(SERVICE_ACCOUNT)
    firebase_admin.initialize_app(cred)
    log.info("Firebase Admin SDK initialized")
except Exception as e:
    log.error(f"Firebase init error: {e}")

def _token_by_did(called_did):
    """FCM token for the user whose DEDICATED DID was called (robust tenant key, since
    the Diversion header is unreliable). '' unless exactly one user owns that DID."""
    d = re.sub(r"[^0-9]", "", called_did or "")
    if not d:
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        # Same claimant rule as notify_incoming.get_token_by_did: a user moved off
        # this DID (prev_did) still counts until a call reaches their new DID.
        rows = conn.execute(
            "SELECT fcm_token FROM users "
            "WHERE replace(replace(did_number,'+',''),' ','') = ? "
            "OR replace(replace(prev_did,'+',''),' ','') = ?", (d, d)
        ).fetchall()
        conn.close()
        if len(rows) == 1 and rows[0][0]:
            return rows[0][0]
    except Exception as e:
        log.warning(f"did token lookup failed: {e}")
    return ""


def _token_by_number(number):
    """FCM token by the user's own number (the Diversion / ORIGINAL_CALLED value),
    digits-only suffix match like notify_incoming. '' unless exactly one user."""
    d = re.sub(r"[^0-9]", "", number or "")
    if len(d) < 8:
        return ""
    try:
        conn = sqlite3.connect(DB_PATH, timeout=30)
        rows = conn.execute("SELECT fcm_token FROM users WHERE phone_number LIKE ?",
                            (f"%{d[-9:]}",)).fetchall()
        conn.close()
        if len(rows) == 1 and rows[0][0]:
            return rows[0][0]
    except Exception as e:
        log.warning(f"number token lookup failed: {e}")
    return ""


def send_fcm_alert(keywords, transcript, scam_type, caller_number="", confidence=0.9,
                   called_did="", user_number=""):
    try:
        # Dedicated DID first, then the user's own number. No single-user fallback
        # file any more: it held a dead token, so alerts silently went nowhere (12-07).
        token = _token_by_did(called_did) or _token_by_number(user_number)
        if not token:
            log.warning("No FCM token for this call's user — alert not delivered")
            return
        message = messaging.Message(
            data={
                "type":          "scam_alert",
                "keywords":      ", ".join(keywords),
                "transcript":    transcript[:1000],
                "scam_type":     scam_type,
                "caller_number": caller_number,
                "confidence":    str(confidence),
            },
            android=messaging.AndroidConfig(priority="high"),
            token=token,
        )
        response = messaging.send(message)
        log.info(f"FCM sent ({scam_type}): {response}")
    except Exception as e:
        log.error(f"FCM error: {e}")

# ---------------------------------------------------------------------------
# AGI helpers
# ---------------------------------------------------------------------------

def agi_send(cmd):
    sys.stdout.write(cmd + "\n")
    sys.stdout.flush()

def agi_init():
    agi_vars = {}
    while True:
        line = sys.stdin.readline()
        if line.strip() == "":
            break
        if ":" in line:
            key, _, value = line.partition(":")
            agi_vars[key.strip()] = value.strip()
    return agi_vars

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

def main():
    agi_vars = agi_init()
    caller_number = agi_vars.get("agi_callerid", "")
    # The dialed DID — robust tenant key for dedicated-DID users (the EAGI path has no
    # app-supplied phone number, so without this it falls back to the single-user file).
    called_did = agi_vars.get("agi_extension", "")
    # The user's own number (Diversion), for users on the shared DID. Read before any
    # other AGI command so the reply line is this one.
    agi_send("GET VARIABLE ORIGINAL_CALLED")
    _m = re.search(r"\((.*)\)", sys.stdin.readline())
    user_number = _m.group(1) if _m else ""
    log.info(f"Call from: {caller_number} called_did={called_did} user=…{user_number[-4:]}")
    agi_send('VERBOSE "VocaGuard scam detector v3 started" 1')

    # English Vosk — real-time streaming
    try:
        model_en = Model(MODEL_PATH_EN)
        rec_en = KaldiRecognizer(model_en, SAMPLE_RATE)
        log.info("English Vosk model loaded")
    except Exception as e:
        log.error(f"Vosk model load error: {e}")
        return

    # Whisper base — multilingual (Hebrew, Russian, Arabic, auto-detect)
    whisper_model = None
    try:
        whisper_model = WhisperModel("small", device="cpu", compute_type="int8")
        log.info("Whisper base model loaded")
    except Exception as e:
        log.warning(f"Whisper load error — non-English detection disabled: {e}")

    audio_fd       = 3
    alerted        = False
    resample_state = None
    whisper_buf    = bytearray()

    # Sliding window: deque of (monotonic_timestamp, text) tuples
    transcript_win  = deque()
    # Full transcript kept separately for FCM display (no expiry)
    transcript_disp = ""

    def add_text(text: str, label: str):
        nonlocal transcript_disp
        transcript_win.append((time.monotonic(), text))
        transcript_disp += " " + text
        # No call text in server logs (privacy policy: transcripts never stored on the server). Metadata only.
        log.info(f"STT-{label}: {len(text)} chars")

    def get_window_text() -> str:
        now = time.monotonic()
        while transcript_win and now - transcript_win[0][0] > WINDOW_SECONDS:
            transcript_win.popleft()
        return " ".join(t for _, t in transcript_win)

    def check_and_alert(label: str):
        nonlocal alerted
        if alerted:
            return
        is_scam, all_signals, total_score, mode = detect_scam_combined(get_window_text())
        if is_scam:
            conf = score_to_confidence(total_score)
            scam_type = classify_scam_type(all_signals, transcript_disp)
            log.warning(
                f"SCAM DETECTED ({label}): type={scam_type} mode={mode} "
                f"score={total_score} confidence={conf} signals={all_signals}"
            )
            send_fcm_alert(all_signals, transcript_disp.strip(),
                           scam_type, caller_number, conf, called_did=called_did,
                           user_number=user_number)
            alerted = True

    log.info("Audio analysis started")
    try:
        while True:
            data = os.read(audio_fd, 3200)
            if not data:
                log.info("Audio stream ended")
                break

            # EAGI delivers 8 kHz SLIN; upsample to 16 kHz for Vosk / Whisper
            resampled, resample_state = audioop.ratecv(
                data, 2, 1, 8000, 16000, resample_state
            )

            # English: Vosk streaming (fires on sentence boundary)
            if rec_en.AcceptWaveform(resampled):
                text = json.loads(rec_en.Result()).get("text", "").strip()
                if text:
                    add_text(text, "EN")
                    check_and_alert("vosk-en")

            # Multilingual: Whisper every 2 seconds
            whisper_buf.extend(resampled)
            if len(whisper_buf) >= WHISPER_CHUNK_BYTES:
                if whisper_model:
                    try:
                        audio_np = (
                            np.frombuffer(bytes(whisper_buf), dtype=np.int16)
                              .astype(np.float32) / 32768.0
                        )
                        segments, info = whisper_model.transcribe(
                            audio_np,
                            language=None,      # auto-detect: HE, RU, AR, mixed
                            beam_size=5,
                            best_of=3,
                            vad_filter=True,
                        )
                        text = " ".join(seg.text for seg in segments).strip()
                        if text:
                            add_text(text, f"ML({info.language})")
                            check_and_alert("whisper-ml")
                    except Exception as e:
                        log.warning(f"Whisper error: {e}")
                whisper_buf.clear()

    except OSError as e:
        log.info(f"Audio fd closed: {e}")
    except Exception as e:
        log.error(f"Unexpected error: {e}")

    # Final flush
    final_en = json.loads(rec_en.FinalResult()).get("text", "").strip()
    if final_en:
        add_text(final_en, "EN-final")

    if whisper_buf and whisper_model:
        try:
            audio_np = (
                np.frombuffer(bytes(whisper_buf), dtype=np.int16)
                  .astype(np.float32) / 32768.0
            )
            segments, info = whisper_model.transcribe(
                audio_np, language=None, beam_size=5, best_of=5, vad_filter=True,
            )
            text = " ".join(seg.text for seg in segments).strip()
            if text:
                add_text(text, f"ML({info.language})-final")
        except Exception as e:
            log.warning(f"Whisper final error: {e}")

    check_and_alert("final")
    log.info(f"Call ended. transcript_chars={len(transcript_disp.strip())}")


if __name__ == "__main__":
    main()