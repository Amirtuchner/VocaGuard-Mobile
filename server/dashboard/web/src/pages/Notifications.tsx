import { useCallback, useEffect, useState, type FormEvent } from "react";
import { ApiError, get, post, type Delivery, type NotifyData, type Recipient } from "../api";
import { fmtTime, scamTypeName, useI18n, type Key } from "../i18n";

type Kind = Recipient["kind"];
const KINDS: Kind[] = ["sms", "email", "webhook"];
const CONFIDENCE = [0, 0.7, 0.8, 0.9];

type Filters = { types: string[]; min_confidence: number; include_missed: boolean };

export default function Notifications({ canEdit }: { canEdit: boolean }) {
  const { t, lang } = useI18n();
  const [data, setData] = useState<NotifyData | null>(null);
  const [deliveries, setDeliveries] = useState<Delivery[]>([]);
  const [err, setErr] = useState<string | null>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const [adding, setAdding] = useState(false);
  const [editing, setEditing] = useState<number | null>(null);

  const load = useCallback(() => {
    get<NotifyData>("/api/notify").then(setData, () => setErr(t("error")));
    get<{ items: Delivery[] }>("/api/notify/deliveries?limit=30").then((r) => setDeliveries(r.items), () => {});
  }, [t]);

  useEffect(() => {
    load();
    const id = setInterval(load, 15000);
    return () => clearInterval(id);
  }, [load]);

  const act = async (fn: () => Promise<unknown>, done?: string) => {
    setErr(null);
    setNotice(null);
    try {
      await fn();
      if (done) setNotice(done);
      load();
      return true;
    } catch (e) {
      const code = e instanceof ApiError ? e.code : "error";
      setErr(["bad_phone", "bad_email", "bad_url", "too_many", "exists", "rate_limited"].includes(code)
        ? t(code as Key) : t("error"));
      return false;
    }
  };

  if (!data) return err ? <p className="error">{err}</p> : <p className="muted">{t("loading")}</p>;

  const name = (r: Recipient) => r.label || r.target;
  const summary = (r: Recipient) => [
    r.types.length ? t("typesCount", { n: r.types.length }) : t("allTypes"),
    r.min_confidence > 0 ? `${t("minConfidence")} ${Math.round(r.min_confidence * 100)}%` : null,
    r.include_missed ? t("includeMissed") : null,
  ].filter(Boolean).join(" · ");

  return (
    <>
      <div className="row-gap" style={{ justifyContent: "space-between", marginBottom: 4 }}>
        <h1>{t("notifications")}</h1>
        <label className="row-gap small">
          <span className="muted">{t("msgLanguage")}</span>
          <select className="input" value={data.language} disabled={!canEdit}
            onChange={(e) => act(() => post("/api/settings", { language: e.target.value }))}>
            <option value="he">עברית</option>
            <option value="en">English</option>
          </select>
        </label>
      </div>
      <p className="lead">{t("notifyLead")}</p>
      {err && <div className="banner warn" role="alert">{err}</div>}
      {notice && <div className="banner ok" role="status">{notice}</div>}

      <section className="card" style={{ marginBottom: 16 }}>
        <div className="row-gap" style={{ justifyContent: "space-between", marginBottom: 8 }}>
          <h2 style={{ margin: 0 }}>{t("recipients")}</h2>
          {canEdit && !adding && <button className="btn primary" onClick={() => setAdding(true)}>{t("addRecipient")}</button>}
        </div>
        {adding && (
          <AddForm data={data} onCancel={() => setAdding(false)}
            onAdd={async (body) => { if (await act(() => post("/api/notify", body))) setAdding(false); }} />
        )}
        {data.recipients.length === 0 && !adding && <p className="empty">{t("noData")}</p>}
        {data.recipients.map((r) => (
          <div className="alert-row" key={r.id} style={r.enabled ? undefined : { opacity: 0.6 }}>
            <div>
              <div className="row-gap">
                <span className="pill false_alarm">{t(`kind_${r.kind}` as Key)}</span>
                <b>{name(r)}</b>
                {!r.enabled && <span className="pill open">{t("disabled")}</span>}
                {r.label && <span className="muted small" dir="ltr">{r.target}</span>}
              </div>
              <div className="alert-meta" style={{ marginTop: 4 }}>
                <span>{summary(r)}</span>
                <span>
                  {t("lastDelivery")}:{" "}
                  {!r.last_at ? t("never_sent") : r.last_status === "ok"
                    ? <span style={{ color: "var(--ok)" }}>{t("ok")} · {fmtTime(r.last_at, lang)}</span>
                    : <span style={{ color: "var(--danger)" }} dir="auto">{r.last_status} · {fmtTime(r.last_at, lang)}</span>}
                </span>
              </div>
              {r.kind === "webhook" && r.secret && (
                <div className="alert-reason small">
                  <div className="row-gap">
                    <span>{t("secret")}:</span>
                    <span className="code" dir="ltr" style={{ overflowWrap: "anywhere" }}>{r.secret}</span>
                    {canEdit && <button className="btn small" onClick={() => act(() => post(`/api/notify/${r.id}/rotate-secret`))}>{t("rotate")}</button>}
                  </div>
                  <div className="muted" style={{ marginTop: 6 }}>{t("webhookHelp")}</div>
                  <div className="code small" dir="ltr" style={{ textAlign: "left", marginTop: 4, overflowWrap: "anywhere" }}>
                    sha256=HMAC_SHA256(secret, X-VocaGuard-Timestamp + "." + body)
                  </div>
                </div>
              )}
              {editing === r.id && (
                <FilterEditor types={data.scam_types} initial={r}
                  onCancel={() => setEditing(null)}
                  onSave={async (f) => { if (await act(() => post(`/api/notify/${r.id}/update`, f))) setEditing(null); }} />
              )}
            </div>
            {canEdit && (
              <div className="alert-actions">
                <button className="btn small" onClick={() => act(() => post(`/api/notify/${r.id}/update`, { enabled: !r.enabled }))}>
                  {r.enabled ? t("turnOff") : t("turnOn")}
                </button>
                <button className="btn small" disabled={!r.enabled}
                  onClick={() => act(() => post(`/api/notify/${r.id}/test`), t("testQueued"))}>{t("sendTest")}</button>
                <button className="btn small" onClick={() => setEditing(editing === r.id ? null : r.id)}>{t("editFilters")}</button>
                <button className="btn small danger" onClick={() => {
                  if (confirm(t("confirmDelete", { name: name(r) }))) act(() => post(`/api/notify/${r.id}/delete`));
                }}>{t("remove")}</button>
              </div>
            )}
          </div>
        ))}
      </section>

      <section className="card">
        <h2>{t("deliveries")}</h2>
        {deliveries.length === 0 ? <p className="empty">{t("noData")}</p> : (
          <div className="table-wrap">
            <table>
              <thead><tr><th>{t("time")}</th><th>{t("recipients")}</th><th>{t("type")}</th><th>{t("status")}</th></tr></thead>
              <tbody>
                {deliveries.map((d) => (
                  <tr key={d.id}>
                    <td style={{ whiteSpace: "nowrap" }}>{fmtTime(d.sent_at || d.created_at, lang)}</td>
                    <td dir="auto">{d.recipient ?? "—"}</td>
                    <td>{d.test ? t("test") : t("alertNo", { n: d.alert_id ?? "" })}</td>
                    <td>
                      <span className={`pill ${d.status === "sent" ? "handled" : d.status === "failed" ? "open" : "missed"}`}>
                        {t(d.status as Key)}
                      </span>
                      {d.error && <div className="muted small" dir="ltr" style={{ textAlign: "start" }}>{d.error}</div>}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </section>
    </>
  );
}

function AddForm({ data, onAdd, onCancel }: {
  data: NotifyData;
  onAdd: (body: object) => void;
  onCancel: () => void;
}) {
  const { t } = useI18n();
  const [kind, setKind] = useState<Kind>("sms");
  const [target, setTarget] = useState("");
  const [label, setLabel] = useState("");
  const [filters, setFilters] = useState<Filters>({ types: [], min_confidence: 0, include_missed: true });

  const submit = (e: FormEvent) => {
    e.preventDefault();
    onAdd({ kind, target, label, ...filters });
  };

  return (
    <form className="alert-reason" onSubmit={submit} style={{ marginBottom: 12 }}>
      <div className="row-gap" role="radiogroup">
        {KINDS.map((k) => (
          <button type="button" key={k} className="chip" aria-pressed={kind === k}
            disabled={k === "email" && !data.email_available} onClick={() => setKind(k)}>{t(`kind_${k}` as Key)}</button>
        ))}
      </div>
      {!data.email_available && <p className="muted small">{t("emailUnavailable")}</p>}
      <div className="grid" style={{ gridTemplateColumns: "repeat(auto-fit, minmax(220px, 1fr))", marginTop: 10 }}>
        <label className="field" style={{ margin: 0 }}>
          <span>{t(`target_${kind}` as Key)}</span>
          <input className="input" dir="ltr" required value={target} onChange={(e) => setTarget(e.target.value)}
            type={kind === "email" ? "email" : kind === "webhook" ? "url" : "tel"}
            placeholder={kind === "sms" ? "05X-XXX-XXXX" : kind === "webhook" ? "https://" : ""} />
        </label>
        <label className="field" style={{ margin: 0 }}>
          <span>{t("labelOptional")}</span>
          <input className="input" maxLength={60} value={label} onChange={(e) => setLabel(e.target.value)} />
        </label>
      </div>
      <FilterFields types={data.scam_types} value={filters} onChange={setFilters} />
      <div className="row-gap" style={{ marginTop: 12 }}>
        <button className="btn primary">{t("add")}</button>
        <button type="button" className="btn" onClick={onCancel}>{t("cancel")}</button>
      </div>
    </form>
  );
}

function FilterEditor({ types, initial, onSave, onCancel }: {
  types: string[];
  initial: Recipient;
  onSave: (f: Filters) => void;
  onCancel: () => void;
}) {
  const { t } = useI18n();
  const [f, setF] = useState<Filters>({
    types: initial.types, min_confidence: initial.min_confidence, include_missed: initial.include_missed,
  });
  return (
    <div className="alert-reason">
      <FilterFields types={types} value={f} onChange={setF} />
      <div className="row-gap" style={{ marginTop: 12 }}>
        <button className="btn small primary" onClick={() => onSave(f)}>{t("save")}</button>
        <button className="btn small" onClick={onCancel}>{t("cancel")}</button>
      </div>
    </div>
  );
}

function FilterFields({ types, value, onChange }: { types: string[]; value: Filters; onChange: (f: Filters) => void }) {
  const { t, lang } = useI18n();
  const all = value.types.length === 0;
  const toggle = (x: string) => {
    const next = all ? [x] : value.types.includes(x) ? value.types.filter((y) => y !== x) : [...value.types, x];
    onChange({ ...value, types: next.length === types.length ? [] : next });
  };
  return (
    <div style={{ marginTop: 12 }}>
      <div className="small muted" style={{ marginBottom: 6 }}>{t("scamTypes")}</div>
      <div className="row-gap">
        <button type="button" className="chip" aria-pressed={all} onClick={() => onChange({ ...value, types: [] })}>
          {t("allTypes")}
        </button>
        {types.map((x) => (
          <button type="button" key={x} className="chip small" aria-pressed={!all && value.types.includes(x)}
            onClick={() => toggle(x)}>{scamTypeName(x, lang)}</button>
        ))}
      </div>
      <div className="row-gap" style={{ marginTop: 12 }}>
        <label className="row-gap small">
          <span className="muted">{t("minConfidence")}</span>
          <select className="input" value={value.min_confidence}
            onChange={(e) => onChange({ ...value, min_confidence: Number(e.target.value) })}>
            {CONFIDENCE.map((c) => <option key={c} value={c}>{c ? `${c * 100}%` : t("anyConfidence")}</option>)}
          </select>
        </label>
        <label className="row-gap small">
          <input type="checkbox" checked={value.include_missed}
            onChange={(e) => onChange({ ...value, include_missed: e.target.checked })} />
          {t("includeMissed")}
        </label>
      </div>
    </div>
  );
}
