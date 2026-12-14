import { useEffect, useState } from "react";
import { get, type Activity as Item } from "../api";
import { fmtTime, useI18n } from "../i18n";

const ACTIONS: Record<string, { en: string; he: string }> = {
  org_created: { en: "Organization created", he: "הארגון נוצר" },
  invite_created: { en: "Invite code created", he: "נוצר קוד הצטרפות" },
  invite_revoked: { en: "Invite code revoked", he: "קוד הצטרפות בוטל" },
  member_joined: { en: "Member joined", he: "עובד/ת הצטרף/ה" },
  member_left: { en: "Member left", he: "עובד/ת עזב/ה" },
  member_renamed: { en: "Member renamed", he: "שם עובד/ת שונה" },
  member_deleted_account: { en: "Member deleted their account", he: "עובד/ת מחק/ה את החשבון" },
  alert_status: { en: "Alert updated", he: "התראה עודכנה" },
  admin_login: { en: "Dashboard sign-in", he: "כניסה ללוח הבקרה" },
  admin_added: { en: "Admin added", he: "נוסף מנהל" },
  seats_changed: { en: "Seats changed", he: "מספר המושבים שונה" },
  status_changed: { en: "Plan status changed", he: "סטטוס המנוי שונה" },
  recipient_added: { en: "Notification recipient added", he: "נוסף נמען להתראות" },
  recipient_changed: { en: "Notification recipient changed", he: "נמען התראות עודכן" },
  recipient_removed: { en: "Notification recipient removed", he: "נמען התראות הוסר" },
  recipient_tested: { en: "Test notification sent", he: "נשלחה הודעת בדיקה" },
  webhook_secret_rotated: { en: "Webhook secret replaced", he: "סוד ה-webhook הוחלף" },
  language_changed: { en: "Message language changed", he: "שפת ההודעות שונתה" },
  alerts_exported: { en: "Alerts exported (CSV)", he: "התראות יוצאו (CSV)" },
};

export default function Activity() {
  const { t, lang } = useI18n();
  const [items, setItems] = useState<Item[] | null>(null);
  const [err, setErr] = useState(false);

  useEffect(() => {
    get<{ items: Item[] }>("/api/activity?limit=200").then((r) => setItems(r.items), () => setErr(true));
  }, []);

  if (err) return <p className="error">{t("error")}</p>;
  if (!items) return <p className="muted">{t("loading")}</p>;
  const actor = (a: string) => (a === "cli" || a === "system" ? "VocaGuard" : a.replace(/^(admin|app):/, ""));
  return (
    <>
      <h1>{t("activity")}</h1>
      <section className="card" style={{ marginTop: 16 }}>
        {items.length === 0 ? <p className="empty">{t("noData")}</p> : (
          <div className="table-wrap">
            <table>
              <thead><tr><th>{t("time")}</th><th>{t("actor")}</th><th>{t("action")}</th><th>{t("details")}</th></tr></thead>
              <tbody>
                {items.map((i, n) => (
                  <tr key={n}>
                    <td style={{ whiteSpace: "nowrap" }}>{fmtTime(i.at, lang)}</td>
                    <td dir="ltr" style={{ textAlign: "start" }}>{actor(i.actor)}</td>
                    <td>{ACTIONS[i.action]?.[lang] ?? i.action}</td>
                    <td className="muted small" dir="ltr" style={{ textAlign: "start" }}>{i.detail}</td>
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
