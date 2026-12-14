import { useCallback, useEffect, useState } from "react";
import { get, post, type Invite, type Member } from "../api";
import { fmtDate, useI18n, type Key } from "../i18n";

type Data = { members: Member[]; invites: Invite[]; seats: { used: number; limit: number } };

export default function Members({ canEdit }: { canEdit: boolean }) {
  const { t, lang } = useI18n();
  const [data, setData] = useState<Data | null>(null);
  const [err, setErr] = useState(false);
  const [editing, setEditing] = useState<number | null>(null);
  const [name, setName] = useState("");
  const [copied, setCopied] = useState<string | null>(null);

  const load = useCallback(() => {
    get<Data>("/api/members").then((d) => { setData(d); setErr(false); }, () => setErr(true));
  }, []);
  useEffect(load, [load]);

  const act = async (fn: () => Promise<unknown>) => {
    try {
      await fn();
      load();
    } catch {
      setErr(true);
    }
  };

  const copy = async (code: string) => {
    try {
      await navigator.clipboard.writeText(code);
      setCopied(code);
      setTimeout(() => setCopied(null), 1500);
    } catch {
      /* clipboard blocked */
    }
  };

  if (!data) return err ? <p className="error">{t("error")}</p> : <p className="muted">{t("loading")}</p>;
  const full = data.seats.used >= data.seats.limit;

  return (
    <>
      <h1>{t("members")}</h1>
      <p className="lead">{t("seats")}: <bdi dir="ltr">{data.seats.used} / {data.seats.limit}</bdi></p>
      {err && <p className="error">{t("error")}</p>}

      <section className="card" style={{ marginBottom: 16 }}>
        <div className="table-wrap">
          <table>
            <thead>
              <tr>
                <th>{t("member")}</th><th>{t("status")}</th><th>{t("lastCall")}</th>
                <th>{t("alerts30")}</th><th>{t("joined")}</th>{canEdit && <th />}
              </tr>
            </thead>
            <tbody>
              {data.members.length === 0 && (
                <tr><td colSpan={6} className="empty">{t("noData")}</td></tr>
              )}
              {data.members.map((m) => (
                <tr key={m.id}>
                  <td>
                    {editing === m.id ? (
                      <form className="row-gap" onSubmit={(e) => {
                        e.preventDefault();
                        act(() => post(`/api/members/${m.id}/label`, { label: name }));
                        setEditing(null);
                      }}>
                        <input className="input" style={{ width: 200 }} maxLength={60} value={name} autoFocus
                          onChange={(e) => setName(e.target.value)} />
                        <button className="btn small primary">{t("save")}</button>
                        <button type="button" className="btn small" onClick={() => setEditing(null)}>{t("cancel")}</button>
                      </form>
                    ) : (
                      <>
                        <div><b>{m.label || m.phone}</b></div>
                        {m.label && <div className="muted small" dir="ltr" style={{ textAlign: "start" }}>{m.phone}</div>}
                      </>
                    )}
                  </td>
                  <td><span className={`pill ${m.status}`}>{t(m.status as Key)}</span></td>
                  <td>{fmtDate(m.last_call_at, lang)}</td>
                  <td>{m.alerts_30d}</td>
                  <td>{fmtDate(m.joined_at, lang)}</td>
                  {canEdit && (
                    <td>
                      <div className="row-gap" style={{ justifyContent: "flex-end" }}>
                        <button className="btn small" onClick={() => { setEditing(m.id); setName(m.label || ""); }}>
                          {t("rename")}
                        </button>
                        <button className="btn small danger" onClick={() => {
                          if (confirm(t("confirmRemove", { name: m.label || m.phone })))
                            act(() => post(`/api/members/${m.id}/remove`));
                        }}>{t("remove")}</button>
                      </div>
                    </td>
                  )}
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </section>

      <section className="card">
        <div className="row-gap" style={{ justifyContent: "space-between" }}>
          <h2 style={{ margin: 0 }}>{t("invites")}</h2>
          {canEdit && (
            <button className="btn primary" onClick={() => act(() => post("/api/invites", { days: 30 }))}>
              {t("newCode")}
            </button>
          )}
        </div>
        <p className="muted small">{t("invitesLead")}</p>
        {full && <div className="banner warn">{t("seatsFull")}</div>}
        {data.invites.length === 0 ? <p className="empty">{t("noData")}</p> : (
          <div className="table-wrap">
            <table>
              <thead><tr><th>{t("code")}</th><th>{t("uses")}</th><th>{t("expires")}</th><th /></tr></thead>
              <tbody>
                {data.invites.map((i) => (
                  <tr key={i.code} style={i.valid ? undefined : { opacity: 0.55 }}>
                    <td><span className="code" dir="ltr">{i.code}</span></td>
                    <td>{i.uses}{i.max_uses != null ? ` / ${i.max_uses}` : ""}</td>
                    <td>{i.expires_at ? fmtDate(i.expires_at, lang) : t("never")}</td>
                    <td>
                      <div className="row-gap" style={{ justifyContent: "flex-end" }}>
                        {i.valid && (
                          <button className="btn small" onClick={() => copy(i.code)}>
                            {copied === i.code ? t("copied") : t("copy")}
                          </button>
                        )}
                        {canEdit && (
                          <button className="btn small danger"
                            onClick={() => act(() => post(`/api/invites/${i.code}/revoke`))}>{t("revoke")}</button>
                        )}
                      </div>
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
