import { useEffect, useState, type FormEvent } from "react";
import { ApiError, get, post } from "../api";
import { useI18n, type Key } from "../i18n";
import LangSwitch from "./LangSwitch";

export default function Login({ onSignedIn }: { onSignedIn: () => void }) {
  const { t } = useI18n();
  const [email, setEmail] = useState("");
  const [code, setCode] = useState("");
  const [hint, setHint] = useState<string | null>(null);
  const [busy, setBusy] = useState(false);
  const [err, setErr] = useState<string | null>(null);
  const [demo, setDemo] = useState(false);

  useEffect(() => {
    get<{ demo: boolean }>("/api/config").then((c) => setDemo(c.demo), () => {});
  }, []);

  const fail = (e: unknown) => {
    const c = e instanceof ApiError ? e.code : "error";
    setErr(["wrong_code", "code_expired", "rate_limited", "sms_failed"].includes(c) ? t(c as Key) : t("error"));
  };

  const start = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      const r = await post<{ phone_hint: string }>("/api/login/start", { email });
      setHint(r.phone_hint);
    } catch (ex) {
      fail(ex);
    } finally {
      setBusy(false);
    }
  };

  const verify = async (e: FormEvent) => {
    e.preventDefault();
    setBusy(true);
    setErr(null);
    try {
      await post("/api/login/verify", { email, code });
      onSignedIn();
    } catch (ex) {
      fail(ex);
      setBusy(false);
    }
  };

  return (
    <div className="login-wrap">
      <div className="login card">
        <div className="row-gap" style={{ justifyContent: "space-between", marginBottom: 18 }}>
          <div className="brand">
            <span className="brand-mark">V</span>
            {t("appName")}
          </div>
          <LangSwitch />
        </div>
        {demo ? (
          <>
            <h1>{t("demoTitle")}</h1>
            <p className="muted">{t("demoLead")}</p>
            <a className="btn primary" href="/api/demo/start" style={{ display: "block", textAlign: "center" }}>
              {t("demoOpen")}
            </a>
          </>
        ) : <>
        <h1>{t("signInTitle")}</h1>
        <p className="muted small">{t("dashboard")}</p>
        {hint === null ? (
          <form onSubmit={start}>
            <p className="muted">{t("signInLead")}</p>
            <label className="field">
              <span>{t("email")}</span>
              <input className="input" type="email" required autoComplete="username" dir="ltr"
                value={email} onChange={(e) => setEmail(e.target.value)} autoFocus />
            </label>
            {err && <div className="error" role="alert">{err}</div>}
            <button className="btn primary" disabled={busy || !email} style={{ width: "100%" }}>
              {t("sendCode")}
            </button>
          </form>
        ) : (
          <form onSubmit={verify}>
            <p className="muted">{t("codeSent", { hint })}</p>
            <label className="field">
              <span>{t("code")}</span>
              <input className="input code" inputMode="numeric" autoComplete="one-time-code" maxLength={6}
                required dir="ltr" value={code} onChange={(e) => setCode(e.target.value.replace(/\D/g, ""))} autoFocus />
            </label>
            {err && <div className="error" role="alert">{err}</div>}
            <div className="row-gap">
              <button className="btn primary" disabled={busy || code.length !== 6} style={{ flex: 1 }}>
                {t("signIn")}
              </button>
              <button type="button" className="btn" onClick={() => { setHint(null); setCode(""); setErr(null); }}>
                {t("back")}
              </button>
            </div>
          </form>
        )}
        </>}
      </div>
    </div>
  );
}
