import { useEffect, useState } from "react";
import { post, type Me } from "../api";
import { useI18n, type Key } from "../i18n";
import LangSwitch from "./LangSwitch";
import Overview from "./Overview";
import Alerts from "./Alerts";
import Members from "./Members";
import Activity from "./Activity";
import Notifications from "./Notifications";
import Reports from "./Reports";

const TABS = ["overview", "alerts", "members", "notifications", "reports", "activity"] as const;
type Tab = (typeof TABS)[number];

function tabFromHash(): Tab {
  const h = location.hash.replace(/^#\/?/, "");
  return (TABS as readonly string[]).includes(h) ? (h as Tab) : "overview";
}

export default function Shell({ me, onSignOut, onReload }: { me: Me; onSignOut: () => void; onReload: () => void }) {
  const { t } = useI18n();
  const [tab, setTab] = useState<Tab>(tabFromHash);

  useEffect(() => {
    const on = () => setTab(tabFromHash());
    window.addEventListener("hashchange", on);
    return () => window.removeEventListener("hashchange", on);
  }, []);

  const go = (x: Tab) => {
    location.hash = `/${x}`;
    setTab(x);
  };

  const switchOrg = async (adminId: number) => {
    await post("/api/switch-org", { admin_id: adminId });
    onReload();
  };

  const current = me.orgs.find((o) => o.org_id === me.org.id);
  const canEdit = me.role === "admin";

  return (
    <>
      <header className="topbar no-print">
        <div className="brand">
          <span className="brand-mark">V</span>
          {t("appName")}
        </div>
        {me.orgs.length > 1 ? (
          <select className="input" value={current?.admin_id} onChange={(e) => switchOrg(Number(e.target.value))}
            aria-label="Organization">
            {me.orgs.map((o) => (
              <option key={o.admin_id} value={o.admin_id}>{o.name}</option>
            ))}
          </select>
        ) : (
          <span className="org-name">{me.org.name}</span>
        )}
        <span className="spacer" />
        {!canEdit && <span className="pill false_alarm">{t("readOnly")}</span>}
        <span className="muted small email" dir="ltr">{me.email}</span>
        <LangSwitch />
        <button className="btn small" onClick={onSignOut}>{t("signOut")}</button>
      </header>
      <nav className="tabs no-print" role="tablist">
        {TABS.map((x) => (
          <button key={x} className="tab" role="tab" aria-selected={tab === x} onClick={() => go(x)}>
            {t(x as Key)}
          </button>
        ))}
      </nav>
      <main>
        {me.demo && <div className="banner warn no-print">{t("demoBanner")}</div>}
        {me.org.status !== "active" && <div className="banner warn">{t("suspended")}</div>}
        {tab === "overview" && <Overview onOpen={go} />}
        {tab === "alerts" && <Alerts canEdit={canEdit} showReason={me.org.share_reason} />}
        {tab === "members" && <Members canEdit={canEdit} />}
        {tab === "notifications" && <Notifications canEdit={canEdit} />}
        {tab === "reports" && <Reports />}
        {tab === "activity" && <Activity />}
      </main>
    </>
  );
}
