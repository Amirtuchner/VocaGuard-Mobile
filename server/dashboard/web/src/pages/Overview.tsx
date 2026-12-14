import { useEffect, useState } from "react";
import { get, type Overview as Data } from "../api";
import { fmtDate, scamTypeName, useI18n, type Key } from "../i18n";

const RANGES = [7, 30, 90];

export default function Overview({ onOpen }: { onOpen: (tab: "alerts" | "members") => void }) {
  const { t, lang } = useI18n();
  const [days, setDays] = useState(30);
  const [data, setData] = useState<Data | null>(null);
  const [err, setErr] = useState(false);

  useEffect(() => {
    setErr(false);
    get<Data>(`/api/overview?days=${days}`).then(setData, () => setErr(true));
  }, [days]);

  if (err) return <p className="error">{t("error")}</p>;
  if (!data) return <p className="muted">{t("loading")}</p>;

  const maxType = Math.max(1, ...data.by_type.map((x) => x.count));
  return (
    <>
      <div className="row-gap" style={{ justifyContent: "space-between", marginBottom: 16 }}>
        <div>
          <h1>{t("overview")}</h1>
          <p className="muted small" style={{ margin: 0 }}>{t("privacyNote")}</p>
        </div>
        <div className="row-gap" role="group">
          {RANGES.map((d) => (
            <button key={d} className="chip" aria-pressed={days === d} onClick={() => setDays(d)}>
              {t("last", { n: d })}
            </button>
          ))}
        </div>
      </div>

      <div className="grid kpis" style={{ marginBottom: 16 }}>
        <Kpi label={t("seats")} value={`⁦${data.seats.used} / ${data.seats.limit}⁩`} />
        <Kpi label={t("callsChecked")} value={data.calls_checked.toLocaleString()} />
        <Kpi label={t("scamWarnings")} value={data.alerts.total}
          sub={data.alerts.missed ? `${t("missed")}: ${data.alerts.missed}` : undefined} />
        <Kpi label={t("openAlerts")} value={data.alerts.open} danger={data.alerts.open > 0}
          sub={`${t("falseAlarms")}: ${data.alerts.false_alarm}`} onClick={() => onOpen("alerts")} />
      </div>

      <div className="grid two" style={{ marginBottom: 16 }}>
        <section className="card">
          <h2>{t("alertsPerDay")}</h2>
          <BarChart series={data.series} lang={lang} />
        </section>
        <section className="card">
          <h2>{t("byType")}</h2>
          {data.by_type.length === 0 ? <p className="empty">{t("noData")}</p> : data.by_type.map((x) => (
            <div className="hbar" key={x.type}>
              <span>{scamTypeName(x.type, lang)}</span>
              <div className="hbar-track"><div className="hbar-fill" style={{ width: `${(x.count / maxType) * 100}%` }} /></div>
              <span style={{ fontVariantNumeric: "tabular-nums" }}>{x.count}</span>
            </div>
          ))}
        </section>
      </div>

      <section className="card">
        <h2>{t("needsAttention")}</h2>
        {data.attention.length === 0 ? (
          <p className="muted">{t("allProtected")}</p>
        ) : (
          <div className="table-wrap">
            <table>
              <thead><tr><th>{t("member")}</th><th>{t("status")}</th><th>{t("lastCall")}</th></tr></thead>
              <tbody>
                {data.attention.map((m) => (
                  <tr key={m.id}>
                    <td><button className="btn small" onClick={() => onOpen("members")}>{m.name}</button></td>
                    <td><span className={`pill ${m.status}`}>{t(m.status as Key)}</span></td>
                    <td>{fmtDate(m.last_call_at, lang)}</td>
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

function Kpi({ label, value, sub, danger, onClick }: {
  label: string; value: string | number; sub?: string; danger?: boolean; onClick?: () => void;
}) {
  return (
    <div className="card" onClick={onClick} style={onClick ? { cursor: "pointer" } : undefined}>
      <div className="kpi-label">{label}</div>
      <div className="kpi-value" style={danger ? { color: "var(--danger)" } : undefined}>{value}</div>
      {sub && <div className="kpi-sub">{sub}</div>}
    </div>
  );
}

function BarChart({ series, lang }: { series: { date: string; alerts: number }[]; lang: string }) {
  const W = 600, H = 170, pad = 22;
  const max = Math.max(1, ...series.map((s) => s.alerts));
  const bw = (W - pad) / series.length;
  const label = (d: string) =>
    new Date(d + "T12:00:00").toLocaleDateString(lang === "he" ? "he-IL" : "en-GB", { day: "numeric", month: "short" });
  const ticks = [0, Math.floor(series.length / 2), series.length - 1];
  // Charts read left-to-right (oldest → newest) in both languages.
  return (
    <svg className="chart" viewBox={`0 0 ${W} ${H}`} preserveAspectRatio="none" role="img" style={{ direction: "ltr" }}
      aria-label={series.map((s) => `${s.date}: ${s.alerts}`).join(", ")}>
      <text x={0} y={10}>{max}</text>
      {series.map((s, i) => {
        const h = (s.alerts / max) * (H - pad - 14);
        return (
          <rect key={s.date} className="bar" x={pad + i * bw + bw * 0.15} y={H - pad - h} width={bw * 0.7}
            height={Math.max(h, s.alerts ? 2 : 0)} rx={2}>
            <title>{`${label(s.date)}: ${s.alerts}`}</title>
          </rect>
        );
      })}
      {ticks.map((i) => (
        <text key={i} x={i === 0 ? pad : i === series.length - 1 ? W : pad + i * bw + bw / 2} y={H - 6}
          textAnchor={i === 0 ? "start" : i === series.length - 1 ? "end" : "middle"}>{label(series[i].date)}</text>
      ))}
    </svg>
  );
}
