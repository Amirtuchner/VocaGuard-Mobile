import { createContext, useContext } from "react";

export type Lang = "en" | "he";

const en = {
  appName: "VocaGuard",
  dashboard: "Organization dashboard",
  signInTitle: "Sign in",
  signInLead: "Enter the email your organization registered. We'll text a sign-in code to your phone.",
  email: "Email",
  sendCode: "Send code",
  codeSent: "We sent a 6-digit code by SMS to your phone ending in {hint}. If this email isn't registered, no code is sent.",
  code: "Code",
  signIn: "Sign in",
  back: "Back",
  signOut: "Sign out",
  overview: "Overview",
  alerts: "Alerts",
  members: "Members",
  activity: "Activity",
  last: "Last {n} days",
  seats: "Seats",
  callsChecked: "Calls checked",
  scamWarnings: "Scam warnings",
  openAlerts: "Open alerts",
  falseAlarms: "False alarms",
  missed: "Reported missed",
  alertsPerDay: "Warnings per day",
  byType: "By scam type",
  needsAttention: "Members who may not be protected",
  allProtected: "All members are protected: each one had calls checked by VocaGuard in the last 7 days.",
  noData: "Nothing here yet.",
  status: "Status",
  all: "All",
  open: "Open",
  handled: "Handled",
  false_alarm: "False alarm",
  markHandled: "Mark handled",
  markFalse: "Not a scam",
  reopen: "Reopen",
  member: "Member",
  caller: "Caller",
  time: "Time",
  type: "Type",
  why: "Why",
  confidence: "Confidence",
  detectedBy: "Detected by",
  src_ai: "AI check",
  src_keywords: "Keyword engine",
  src_user: "Member report",
  callerRepeat: "{n} warnings from this caller",
  reasonHidden: "Reason not shared (organization setting).",
  protected: "Protected",
  no_recent_calls: "No calls in 7 days",
  app_removed: "App removed",
  lastCall: "Last call",
  joined: "Joined",
  alerts30: "Warnings (30 d)",
  rename: "Rename",
  remove: "Remove",
  confirmRemove: "Remove {name} from the organization? Their seat becomes free.",
  save: "Save",
  cancel: "Cancel",
  invites: "Invite codes",
  invitesLead: "Employees join in the VocaGuard app: Settings → Join organization → enter the code.",
  newCode: "New code",
  uses: "Used",
  expires: "Expires",
  never: "Never",
  revoke: "Revoke",
  copy: "Copy",
  copied: "Copied",
  seatsFull: "All seats are in use. Contact VocaGuard to add seats.",
  readOnly: "View-only access",
  actor: "Who",
  action: "What",
  details: "Details",
  error: "Something went wrong. Please try again.",
  wrong_code: "Wrong code.",
  code_expired: "The code expired or was tried too many times. Request a new one.",
  rate_limited: "Too many attempts. Wait a few minutes.",
  sms_failed: "We couldn't send the SMS. Try again in a minute.",
  loading: "Loading…",
  more: "Show more",
  ago_now: "just now",
  privacyNote: "Call recordings and transcripts are never shown here.",
  suspended: "This organization's plan is suspended. Members are not protected under it.",
};

const he: typeof en = {
  appName: "VocaGuard",
  dashboard: "לוח בקרה לארגון",
  signInTitle: "כניסה",
  signInLead: "הזינו את כתובת האימייל שהארגון רשם. נשלח קוד כניסה ב-SMS לטלפון שלכם.",
  email: "אימייל",
  sendCode: "שליחת קוד",
  codeSent: "שלחנו קוד בן 6 ספרות ב-SMS לטלפון שמסתיים ב-{hint}. אם האימייל לא רשום, לא נשלח קוד.",
  code: "קוד",
  signIn: "כניסה",
  back: "חזרה",
  signOut: "יציאה",
  overview: "סקירה",
  alerts: "התראות",
  members: "עובדים",
  activity: "פעילות",
  last: "{n} הימים האחרונים",
  seats: "מושבים",
  callsChecked: "שיחות שנבדקו",
  scamWarnings: "אזהרות הונאה",
  openAlerts: "התראות פתוחות",
  falseAlarms: "התראות שווא",
  missed: "דווחו כהונאה שפוספסה",
  alertsPerDay: "אזהרות ליום",
  byType: "לפי סוג הונאה",
  needsAttention: "עובדים שאולי אינם מוגנים",
  allProtected: "כל העובדים מוגנים: לכל אחד מהם נבדקו שיחות על ידי VocaGuard ב-7 הימים האחרונים.",
  noData: "אין עדיין נתונים.",
  status: "סטטוס",
  all: "הכול",
  open: "פתוחה",
  handled: "טופלה",
  false_alarm: "התראת שווא",
  markHandled: "סימון כטופלה",
  markFalse: "לא הונאה",
  reopen: "פתיחה מחדש",
  member: "עובד/ת",
  caller: "מתקשר",
  time: "זמן",
  type: "סוג",
  why: "למה",
  confidence: "ודאות",
  detectedBy: "זוהה על ידי",
  src_ai: "בדיקת AI",
  src_keywords: "מנוע מילות מפתח",
  src_user: "דיווח עובד/ת",
  callerRepeat: "{n} אזהרות מהמתקשר הזה",
  reasonHidden: "הסיבה לא משותפת (הגדרת הארגון).",
  protected: "מוגן/ת",
  no_recent_calls: "אין שיחות 7 ימים",
  app_removed: "האפליקציה הוסרה",
  lastCall: "שיחה אחרונה",
  joined: "הצטרפות",
  alerts30: "אזהרות (30 יום)",
  rename: "שינוי שם",
  remove: "הסרה",
  confirmRemove: "להסיר את {name} מהארגון? המושב יתפנה.",
  save: "שמירה",
  cancel: "ביטול",
  invites: "קודי הצטרפות",
  invitesLead: "עובדים מצטרפים באפליקציית VocaGuard: הגדרות ← הצטרפות לארגון ← הזנת הקוד.",
  newCode: "קוד חדש",
  uses: "שימושים",
  expires: "תוקף",
  never: "ללא",
  revoke: "ביטול קוד",
  copy: "העתקה",
  copied: "הועתק",
  seatsFull: "כל המושבים תפוסים. פנו ל-VocaGuard להוספת מושבים.",
  readOnly: "הרשאת צפייה בלבד",
  actor: "מי",
  action: "מה",
  details: "פרטים",
  error: "משהו השתבש. נסו שוב.",
  wrong_code: "קוד שגוי.",
  code_expired: "תוקף הקוד פג או שנוסה יותר מדי פעמים. בקשו קוד חדש.",
  rate_limited: "יותר מדי ניסיונות. המתינו כמה דקות.",
  sms_failed: "לא הצלחנו לשלוח SMS. נסו שוב בעוד דקה.",
  loading: "טוען…",
  more: "עוד",
  ago_now: "עכשיו",
  privacyNote: "הקלטות ותמלולי שיחות לעולם אינם מוצגים כאן.",
  suspended: "המנוי של הארגון מושהה. העובדים אינם מוגנים במסגרתו.",
};

export const STRINGS = { en, he };
export type Key = keyof typeof en;

const SCAM_TYPES: Record<string, { en: string; he: string }> = {
  BANK_FRAUD: { en: "Bank fraud", he: "הונאת בנק" },
  CEO_IMPERSONATION: { en: "Fake CEO / manager", he: "התחזות למנכ״ל / מנהל" },
  SUPPLIER_FRAUD: { en: "Fake supplier", he: "התחזות לספק" },
  TECH_SUPPORT: { en: "Fake tech support", he: "תמיכה טכנית מזויפת" },
  INVESTMENT_SCAM: { en: "Investment scam", he: "הונאת השקעות" },
  GOVERNMENT_IMPERSONATION: { en: "Fake authority", he: "התחזות לרשות" },
  FAMILY_EMERGENCY: { en: "Family emergency", he: "חירום משפחתי" },
  IMPERSONATION: { en: "Impersonation", he: "התחזות" },
  PRIZE_SCAM: { en: "Prize / lottery", he: "זכייה בפרס" },
  DELIVERY_SCAM: { en: "Fake delivery", he: "משלוח מזויף" },
  UNKNOWN: { en: "Other scam", he: "הונאה אחרת" },
};

export function scamTypeName(type: string, lang: Lang) {
  const t = SCAM_TYPES[type];
  if (t) return t[lang];
  const words = type.toLowerCase().replace(/_/g, " ");
  return words.charAt(0).toUpperCase() + words.slice(1);
}

export type T = (key: Key, vars?: Record<string, string | number>) => string;

export function makeT(lang: Lang): T {
  return (key, vars) => {
    let s: string = STRINGS[lang][key] ?? key;
    if (vars) for (const [k, v] of Object.entries(vars)) s = s.replace(`{${k}}`, String(v));
    return s;
  };
}

export const I18n = createContext<{ lang: Lang; t: T; setLang: (l: Lang) => void }>({
  lang: "en",
  t: makeT("en"),
  setLang: () => {},
});
export const useI18n = () => useContext(I18n);

export function fmtTime(epoch: number | null, lang: Lang) {
  if (!epoch) return "—";
  return new Date(epoch * 1000).toLocaleString(lang === "he" ? "he-IL" : "en-GB", {
    day: "numeric",
    month: "short",
    hour: "2-digit",
    minute: "2-digit",
  });
}

export function fmtDate(epoch: number | null, lang: Lang) {
  if (!epoch) return "—";
  return new Date(epoch * 1000).toLocaleDateString(lang === "he" ? "he-IL" : "en-GB", {
    day: "numeric",
    month: "short",
    year: "numeric",
  });
}
