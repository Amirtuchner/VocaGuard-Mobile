#!/opt/vocaguard-judge-venv/bin/python3
"""VocaGuard LLM judge service (vocaguard-judge.service), 2026-12-03.

Unix-socket service that runs the Haiku -> Opus cascade (llm_judge.cascade) for
scam_detector_bg.py. Separate service + separate venv so the Anthropic SDK and its
dependencies can never break the call path, and the API key is readable only here.

Protocol (one request per connection): 4-byte big-endian length + UTF-8 JSON
  request : {"short": str, "long": str}
  response: {"alert": bool, "scam_type": str, "confidence": float,
             "evidence": [str], "haiku": {...}, "opus": {...} | null, "error"?: str}

Logs verdict metadata only (scores, latency, cost) — never transcript text or
evidence quotes (privacy policy: no call content in server logs).
"""
import json, logging, os, socket, struct, sys, threading, time
from datetime import date

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import anthropic  # noqa: E402
import llm_judge  # noqa: E402

SOCK_PATH = "/var/lib/asterisk/judge.sock"
KEY_FILE = "/opt/vocaguard/anthropic_key.txt"
DAILY_BUDGET_USD = float(os.environ.get("JUDGE_DAILY_BUDGET_USD", "3"))

logging.basicConfig(level=logging.INFO, format="%(asctime)s judge %(levelname)s %(message)s")
log = logging.getLogger("judge")

# Old app builds only know the original ScamType names; an unknown name makes the
# app drop the type, so map the newer ones to a type every build understands.
# The app has had a FAMILY_EMERGENCY type since build 45 (1.0.33).
_TYPE_FOR_APP = {"NONE": "UNKNOWN"}

_spend = {"day": date.today(), "usd": 0.0}
_spend_lock = threading.Lock()


def _cost(model, usage):
    p_in, p_out, p_cr, p_cw = llm_judge.PRICES[model]
    return (usage["in"] * p_in + usage["out"] * p_out
            + usage["cache_read"] * p_cr + usage["cache_write"] * p_cw) / 1e6


def _add_spend(result):
    usd = 0.0
    if result.get("haiku"):
        usd += _cost(llm_judge.HAIKU, result["haiku"]["usage"])
    if result.get("opus"):
        usd += _cost(llm_judge.MODEL, result["opus"]["usage"])
    with _spend_lock:
        if _spend["day"] != date.today():
            _spend["day"], _spend["usd"] = date.today(), 0.0
        _spend["usd"] += usd
        return usd, _spend["usd"]


def _over_budget():
    with _spend_lock:
        return _spend["day"] == date.today() and _spend["usd"] >= DAILY_BUDGET_USD


def _recvall(conn, n):
    buf = b""
    while len(buf) < n:
        chunk = conn.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("client closed")
        buf += chunk
    return buf


def _send(conn, obj):
    data = json.dumps(obj, ensure_ascii=False).encode("utf-8")
    conn.sendall(struct.pack(">I", len(data)) + data)


def _handle(conn, client):
    try:
        conn.settimeout(60)
        n = struct.unpack(">I", _recvall(conn, 4))[0]
        if n > 1_000_000:
            raise ValueError("request too large")
        req = json.loads(_recvall(conn, n).decode("utf-8"))
        if _over_budget():
            log.warning("daily budget $%.2f reached — skipping check", DAILY_BUDGET_USD)
            _send(conn, {"alert": False, "error": "budget"})
            return
        # labelled: CALLER:/USER: lines (stereo calls); context: facts about the
        # caller (2026-12-13). Both optional; old detectors send neither.
        r = llm_judge.cascade(client, req.get("short", ""), req.get("long", ""),
                              context=str(req.get("context", ""))[:500],
                              labelled=bool(req.get("labelled", False)))
        usd, today = _add_spend(r)
        v = r["verdict"]
        raw_type = v.scam_type.value if v else "NONE"
        resp = {
            "alert": r["alert"],
            "scam_type": _TYPE_FOR_APP.get(raw_type, raw_type),
            "raw_type": raw_type,
            "confidence": v.confidence if v else 0.0,
            "evidence": list(v.evidence[:3]) if v else [],
            "haiku": {k: r["haiku"][k] for k in ("conf", "secs", "type")} if r["haiku"] else None,
            "opus": {k: r["opus"][k] for k in ("conf", "secs", "type")} if r["opus"] else None,
        }
        log.info("check: alert=%s type=%s haiku=%s opus=%s cost=$%.4f today=$%.3f",
                 resp["alert"], raw_type, resp["haiku"], resp["opus"], usd, today)
        _send(conn, resp)
    except Exception as e:
        log.warning("check failed: %s", type(e).__name__)
        try:
            _send(conn, {"alert": False, "error": type(e).__name__})
        except Exception:
            pass
    finally:
        conn.close()


def main():
    key = open(KEY_FILE).read().strip()
    # Short timeout + one retry: a check that takes longer is useless mid-call,
    # and the keyword engine keeps working regardless.
    client = anthropic.Anthropic(api_key=key, timeout=20.0, max_retries=1)
    if os.path.exists(SOCK_PATH):
        os.unlink(SOCK_PATH)
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(SOCK_PATH)
    os.chmod(SOCK_PATH, 0o660)   # owner/group asterisk: the per-call detectors
    srv.listen(16)
    log.info("listening on %s (daily budget $%.2f)", SOCK_PATH, DAILY_BUDGET_USD)
    while True:
        conn, _ = srv.accept()
        threading.Thread(target=_handle, args=(conn, client), daemon=True).start()


if __name__ == "__main__":
    main()
