import { useCallback, useEffect, useState } from "react";
import { get, post, type Alert, type AlertStatus } from "../api";
import { fmtTime, scamTypeName, useI18n, type Key } from "../i18n";

const FILTERS: ("" | AlertStatus)[] = ["", "open", "handled", "false_alarm", "missed"];
const PAGE = 50;

export default function Alerts({ canEdit, showReason }: { canEdit: boolean; showReason: boolean }) {
  const { t, lang } = useI18n();
  const [status, setStatus] = useState<"" | AlertStatus>("");
  const [items, setItems] = useState<Alert[] | null>(null);
  const [total, setTotal] = useState(0);
  const [err, setErr] = useState(false);

  const load = useCallback(async (offset = 0) => {
    setErr(false);
    try {
      const r = await get<{ total: number; items: Alert[] }>(
        `/api/alerts?days=365&status=${status}&limit=${PAGE}&offset=${offset}`);
      setTotal(r.total);
      setItems((prev) => (offset && prev ? [...prev, ...r.items] : r.items));
    } catch {
      setErr(true);
    }
  }, [status]);

  useEffect(() => {
    setItems(null);
    load();
    const id = setInterval(() => load(), 30000);   // new alerts show up without a reload
    return () => clearInterval(id);
  }, [load]);

  const setAlert = async (a: Alert, s: AlertStatus) => {
    await post(`/api/alerts/${a.id}/status`, { status: s }).catch(() => setErr(true));
    setItems((xs) => xs?.map((x) => (x.id === a.id ? { ...x, status: s } : x)) ?? null);
  };

  const label = (k: "" | AlertStatus) => (k === "" ? t("all") : k === "missed" ? t("missed") : t(k as Key));

  return (
    <>
      <h1>{t("alerts")}</h1>
      <p className="lead">{t("privacyNote")}</p>
      <div className="filters" role="group">
        {FILTERS.map((f) => (
          <button key={f || "all"} className="chip" aria-pressed={status === f} onClick={() => setStatus(f)}>
            {label(f)}
          </button>
        ))}
      </div>
      {err && <p className="error">{t("error")}</p>}
      <section className="card">
        {items === null ? <p className="muted">{t("loading")}</p> : items.length === 0 ? (
          <p className="empty">{t("noData")}</p>
        ) : items.map((a) => (
          <div className="alert-row" key={a.id}>
            <div>
              <div className="row-gap">
                <span className="alert-title">{scamTypeName(a.scam_type, lang)}</span>
                <span className={`pill ${a.status}`}>{label(a.status)}</span>
              </div>
              <div className="alert-meta">
                <span>{fmtTime(a.created_at, lang)}</span>
                <span>{t("member")}: <b>{a.member}</b></span>
                <span>{t("caller")}: <span dir="ltr">{a.caller}</span></span>
                <span>{t("detectedBy")}: {t(`src_${a.source}` as Key)}</span>
                {a.confidence != null && <span>{t("confidence")}: {Math.round(a.confidence * 100)}%</span>}
                {a.caller_alerts > 1 && <span style={{ color: "var(--danger)" }}>{t("callerRepeat", { n: a.caller_alerts })}</span>}
              </div>
              {a.reason ? <div className="alert-reason"><b>{t("why")}:</b> <bdi dir="auto">{a.reason}</bdi></div>
                : a.source !== "user" && !showReason ? <div className="muted small">{t("reasonHidden")}</div> : null}
            </div>
            {canEdit && a.status !== "missed" && (
              <div className="alert-actions">
                {a.status === "open" ? (
                  <>
                    <button className="btn small primary" onClick={() => setAlert(a, "handled")}>{t("markHandled")}</button>
                    <button className="btn small" onClick={() => setAlert(a, "false_alarm")}>{t("markFalse")}</button>
                  </>
                ) : (
                  <button className="btn small" onClick={() => setAlert(a, "open")}>{t("reopen")}</button>
                )}
              </div>
            )}
          </div>
        ))}
        {items && items.length < total && (
          <div style={{ textAlign: "center", paddingTop: 12 }}>
            <button className="btn" onClick={() => load(items.length)}>{t("more")}</button>
          </div>
        )}
      </section>
    </>
  );
}
