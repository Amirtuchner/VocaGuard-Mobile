import { useEffect, useMemo, useState } from "react";
import { get } from "../api";
import { fmtDate, scamTypeName, useI18n, type Key } from "../i18n";

type Report = {
  organization: string;
  month: string;
  start: number;
  end: number;
  generated_at: number;
  partial: boolean;
  seats: { used: number; limit: number };
  calls_checked: number;
  alerts: number;
  previous: { month: string; calls_checked: number; alerts: number };
  status: { handled: number; open: number; false_alarm: number; missed: number };
  by_type: { type: string; count: number }[];
  by_source: Record<string, number>;
  top_members: { name: string; alerts: number }[];
  repeat_callers: { caller: string; alerts: number; members: number }[];
  weekly: number[];
  notifications_sent: number;
  attention: { name: string; status: string; last_call_at: number | null }[];
};

function lastMonths(n: number): string[] {
  const out: string[] = [];
  const d = new Date();
  d.setDate(1);
  for (let i = 0; i < n; i++) {
    out.push(`${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, "0")}`);
    d.setMonth(d.getMonth() - 1);
  }
  return out;
}

export default function Reports() {
  const { t, lang } = useI18n();
  const months = useMemo(() => lastMonths(12), []);
  const [month, setMonth] = useState(months[0]);
  const [r, setR] = useState<Report | null>(null);
  const [err, setErr] = useState(false);

  useEffect(() => {
    setR(null);
    setErr(false);
    get<Report>(`/api/report?month=${month}`).then(setR, () => setErr(true));
  }, [month]);

  const monthName = (m: string) =>
    new Date(`${m}-15T12:00:00`).toLocaleDateString(lang === "he" ? "he-IL" : "en-GB", { month: "long", year: "numeric" });

  const delta = (now: number, before: number) => {
    if (!before || r?.partial) return null;   // a month in progress vs. a full month misleads
    const pct = Math.round(((now - before) / before) * 100);
    return `${pct > 0 ? "+" : ""}${pct}% ${t("vsPrevious")}`;
  };

  return (
    <>
      <div className="row-gap no-print" style={{ justifyContent: "space-between", marginBottom: 16 }}>
        <h1>{t("reports")}</h1>
        <div className="row-gap">
          <select className="input" value={month} onChange={(e) => setMonth(e.target.value)} aria-label={t("month")}>
            {months.map((m) => <option key={m} value={m}>{monthName(m)}</option>)}
          </select>
          <a className="btn" href={`/api/alerts.csv?month=${month}`}>{t("downloadCsv")}</a>
          <button className="btn primary" onClick={() => window.print()} disabled={!r}>{t("printPdf")}</button>
        </div>
      </div>
      {err && <p className="error">{t("error")}</p>}
      {!r && !err && <p className="muted">{t("loading")}</p>}
      {r && (
        <article className="card report">
          <header className="report-head">
            <div className="brand"><span className="brand-mark">V</span>VocaGuard</div>
            <h1 style={{ marginTop: 12 }}>
              {t("monthlyReport")}: {monthName(r.month)}{r.partial ? ` (${t("soFar")})` : ""}
            </h1>
            <p className="muted" style={{ margin: 0 }}>
              {r.organization} · {t("generated")} {fmtDate(r.generated_at, lang)}
            </p>
          </header>

          <div className="grid kpis report-kpis">
            <Kpi label={t("callsChecked")} value={r.calls_checked.toLocaleString()}
              sub={delta(r.calls_checked, r.previous.calls_checked)} />
            <Kpi label={t("scamWarnings")} value={r.alerts} sub={delta(r.alerts, r.previous.alerts)} />
            <Kpi label={t("handled")} value={r.status.handled}
              sub={`${t("open")}: ${r.status.open} · ${t("falseAlarms")}: ${r.status.false_alarm}`} />
            <Kpi label={t("seats")} value={`⁦${r.seats.used} / ${r.seats.limit}⁩`}
              sub={`${t("notificationsSent")}: ${r.notifications_sent}`} />
          </div>

          <p className="report-summary">
            {r.alerts === 0
              ? t("summaryNone", { calls: r.calls_checked.toLocaleString() })
              : t("summary", { calls: r.calls_checked.toLocaleString(), alerts: r.alerts,
                               members: r.top_members.length })}
            {r.status.missed > 0 && " " + t("summaryMissed", { n: r.status.missed })}
            {r.partial && " " + t("partialNote")}
          </p>

          <div className="grid two-even">
            <section>
              <h2>{t("byType")}</h2>
              <Table empty={t("noData")} head={[t("type"), t("scamWarnings")]}
                rows={r.by_type.map((x) => [scamTypeName(x.type, lang), x.count])} />
            </section>
            <section>
              <h2>{t("mostTargeted")}</h2>
              <Table empty={t("noData")} head={[t("member"), t("scamWarnings")]}
                rows={r.top_members.map((x) => [x.name, x.alerts])} />
            </section>
            <section>
              <h2>{t("repeatCallers")}</h2>
              <Table empty={t("noRepeat")} head={[t("caller"), t("scamWarnings"), t("members")]}
                rows={r.repeat_callers.map((x) => [<span dir="ltr">{x.caller}</span>, x.alerts, x.members])} />
            </section>
            <section>
              <h2>{t("weekByWeek")}</h2>
              <Table empty={t("noData")} head={[t("week"), t("scamWarnings")]}
                rows={r.weekly.map((n, i) => [t("weekN", { n: i + 1 }), n])} />
            </section>
          </div>

          <section style={{ marginTop: 20 }}>
            <h2>{t("needsAttention")}</h2>
            {r.attention.length === 0 ? <p className="muted">{t("allProtected")}</p> : (
              <Table empty="" head={[t("member"), t("status"), t("lastCall")]}
                rows={r.attention.map((a) => [a.name, t(a.status as Key), fmtDate(a.last_call_at, lang)])} />
            )}
          </section>

          <footer className="muted small report-foot">
            {t("reportFoot")}
          </footer>
        </article>
      )}
    </>
  );
}

function Kpi({ label, value, sub }: { label: string; value: string | number; sub?: string | null }) {
  return (
    <div className="kpi-box">
      <div className="kpi-label">{label}</div>
      <div className="kpi-value">{value}</div>
      {sub && <div className="kpi-sub">{sub}</div>}
    </div>
  );
}

function Table({ head, rows, empty }: { head: string[]; rows: (string | number | JSX.Element)[][]; empty: string }) {
  if (rows.length === 0) return <p className="muted">{empty}</p>;
  return (
    <table>
      <thead><tr>{head.map((h) => <th key={h}>{h}</th>)}</tr></thead>
      <tbody>
        {rows.map((r, i) => <tr key={i}>{r.map((c, j) => <td key={j}>{c}</td>)}</tr>)}
      </tbody>
    </table>
  );
}
