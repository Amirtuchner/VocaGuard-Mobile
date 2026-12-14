export class ApiError extends Error {
  constructor(public status: number, public code: string) {
    super(code);
  }
}

async function call<T>(method: "GET" | "POST", path: string, body?: unknown): Promise<T> {
  const res = await fetch(path, {
    method,
    credentials: "same-origin",
    headers: {
      "X-VG-Dash": "1",
      ...(body !== undefined ? { "Content-Type": "application/json" } : {}),
    },
    body: body !== undefined ? JSON.stringify(body) : undefined,
  });
  if (!res.ok) {
    let code = "error";
    try {
      const j = await res.json();
      code = j.detail || j.error || code;
    } catch {
      /* not JSON */
    }
    if (res.status === 401 && code === "signed_out") window.dispatchEvent(new Event("vg-signed-out"));
    throw new ApiError(res.status, code);
  }
  return res.json() as Promise<T>;
}

export const get = <T,>(path: string) => call<T>("GET", path);
export const post = <T,>(path: string, body: unknown = {}) => call<T>("POST", path, body);

export type Org = {
  id: number;
  name: string;
  seat_limit: number;
  plan: string;
  status: string;
  share_reason: boolean;
  retention_days: number;
};
export type Me = {
  email: string;
  role: "admin" | "viewer";
  org: Org;
  orgs: { admin_id: number; org_id: number; name: string }[];
};
export type MemberStatus = "protected" | "no_recent_calls" | "app_removed";
export type Overview = {
  days: number;
  seats: { used: number; limit: number };
  calls_checked: number;
  alerts: { total: number; open: number; handled: number; false_alarm: number; missed: number };
  by_type: { type: string; count: number }[];
  series: { date: string; alerts: number }[];
  attention: { id: number; name: string; status: MemberStatus; last_call_at: number | null }[];
};
export type AlertStatus = "open" | "handled" | "false_alarm" | "missed";
export type Alert = {
  id: number;
  created_at: number;
  member: string;
  source: "ai" | "keywords" | "user";
  scam_type: string;
  confidence: number | null;
  reason: string | null;
  caller: string;
  caller_alerts: number;
  status: AlertStatus;
  status_at: number | null;
  status_by: string | null;
};
export type Member = {
  id: number;
  label: string | null;
  phone: string;
  joined_at: number;
  status: MemberStatus;
  last_call_at: number | null;
  last_seen: number | null;
  alerts_30d: number;
};
export type Invite = { code: string; uses: number; max_uses: number | null; expires_at: number | null; valid: boolean };
export type Activity = { at: number; actor: string; action: string; detail: string | null };
