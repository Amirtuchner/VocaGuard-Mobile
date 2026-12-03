"""Evaluate the LLM judge against real scam recordings and hard legit calls,
side by side with the keyword engine (server/scam_detector.py).

Simulates a live call: transcript arrives in 8 s chunks; the judge looks at the
last 90 s every 2 chunks (16 s). Alert = is_scam and confidence >= ALERT_CONF.

  python ml_training/llm_judge/eval_judge.py [--only ID_SUBSTR] [--max-calls N]

Real-call transcripts are read from ml_training/real_recordings/ (gitignored):
  NN.txt                 full-text transcripts (split into ~22-word pseudo-chunks)
  *.chunks.txt           "[  40.0s] text" lines from the live-path replay
Results (with quotes from real calls) go to real_recordings/llm_judge_results.json.
"""
from __future__ import annotations

import argparse, glob, json, os, re, statistics, sys, types

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
REC = os.path.join(ROOT, "ml_training", "real_recordings")
sys.path.insert(0, HERE)
from judge import judge, make_client, MODEL, PRICES  # noqa: E402

CHUNK_S = 8.0
WINDOW_S = 90.0
EVERY = 2
ALERT_CONF = 0.85


def load_keyword_engine():
    """Import server/scam_detector.py without its audio/Firebase dependencies."""
    for name in ("vosk", "faster_whisper", "firebase_admin", "numpy"):
        m = types.ModuleType(name)
        m.Model = m.KaldiRecognizer = m.WhisperModel = object
        m.credentials = types.SimpleNamespace(Certificate=lambda *_: None)
        m.messaging = types.SimpleNamespace()
        m.initialize_app = lambda *a, **k: None
        sys.modules.setdefault(name, m)
    sys.modules.setdefault("firebase_admin.credentials", sys.modules["firebase_admin"].credentials)
    sys.modules.setdefault("firebase_admin.messaging", sys.modules["firebase_admin"].messaging)
    src = open(os.path.join(ROOT, "server", "scam_detector.py"), encoding="utf-8").read()
    src = src.split('if __name__')[0].replace('"/var/log/vocaguard_agi.log"', repr(os.devnull))
    ns: dict = {}
    exec(compile(src, "scam_detector.py", "exec"), ns)
    return ns["detect_scam_combined"]


def load_cases():
    cases = []
    for path in sorted(glob.glob(os.path.join(REC, "[0-9][0-9].txt"))):
        text = open(path, encoding="utf-8").read().split("\n\n", 1)[-1]
        words = text.split()
        chunks = [" ".join(words[i:i + 22]) for i in range(0, len(words), 22)]
        cases.append({"id": "real_" + os.path.basename(path)[:-4], "kind": "scam", "chunks": chunks})
    for path in sorted(glob.glob(os.path.join(REC, "*.chunks.txt"))):
        chunks = [m.group(1) for line in open(path, encoding="utf-8")
                  if (m := re.match(r"\[\s*[\d.]+s\]\s?(.*)", line)) and m.group(1).strip()]
        cases.append({"id": "real_" + os.path.basename(path).split(".")[0], "kind": "scam", "chunks": chunks})
    for c in json.load(open(os.path.join(HERE, "legit_cases.json"), encoding="utf-8")):
        cases.append({"id": "legit_" + c["id"], "kind": "legit", "chunks": c["chunks"]})
    return cases


def window(chunks, upto):
    n = int(WINDOW_S // CHUNK_S)
    return "\n".join(chunks[max(0, upto - n):upto])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--max-calls", type=int, default=12, help="judge calls per case (cost cap)")
    ap.add_argument("--model", default=MODEL)
    args = ap.parse_args()

    detect_kw = load_keyword_engine()
    client = make_client()
    results, latencies, cost = [], [], 0.0
    p_in, p_out, p_cr, p_cw = PRICES[args.model]

    for case in load_cases():
        if args.only and args.only not in case["id"]:
            continue
        ch = case["chunks"]
        # keyword engine: every chunk, same 90 s window
        kw_at = next((i * CHUNK_S for i in range(1, len(ch) + 1) if detect_kw(window(ch, i))[0]), None)
        # judge: every EVERY chunks (and on the last chunk)
        points = sorted(set(list(range(EVERY, len(ch) + 1, EVERY)) + [len(ch)]))[: args.max_calls]
        llm_at, verdicts, max_conf = None, [], 0.0
        for i in points:
            v, secs, u = judge(client, window(ch, i), args.model)
            latencies.append(secs)
            cost += (u["in"] * p_in + u["out"] * p_out + u["cache_read"] * p_cr + u["cache_write"] * p_cw) / 1e6
            rec = {"t": i * CHUNK_S, "secs": round(secs, 2), "usage": u,
                   "verdict": v.model_dump(mode="json") if v else "REFUSAL"}
            verdicts.append(rec)
            if v and v.is_scam:
                max_conf = max(max_conf, v.confidence)
            if v and v.is_scam and v.confidence >= ALERT_CONF:
                llm_at = i * CHUNK_S
                break
        r = {"id": case["id"], "kind": case["kind"], "duration_s": len(ch) * CHUNK_S,
             "keyword_at": kw_at, "llm_at": llm_at, "llm_max_scam_conf": max_conf, "calls": verdicts}
        results.append(r)
        last = verdicts[-1]["verdict"] if verdicts else {}
        print(f"{case['id']:32s} {case['kind']:5s} kw={_fmt(kw_at):>6s} llm={_fmt(llm_at):>6s} "
              f"type={(last or {}).get('scam_type', '-') if isinstance(last, dict) else last} "
              f"calls={len(verdicts)}", flush=True)

    scams = [r for r in results if r["kind"] == "scam"]
    legit = [r for r in results if r["kind"] == "legit"]
    summary = {
        "model": args.model, "alert_conf": ALERT_CONF,
        "scam_caught_llm": sum(r["llm_at"] is not None for r in scams),
        "scam_caught_kw": sum(r["keyword_at"] is not None for r in scams),
        "scam_caught_either": sum((r["llm_at"] is not None) or (r["keyword_at"] is not None) for r in scams),
        "scams": len(scams),
        "false_alarms_llm": [r["id"] for r in legit if r["llm_at"] is not None],
        "false_alarms_kw": [r["id"] for r in legit if r["keyword_at"] is not None],
        "legit": len(legit),
        "median_detect_s_llm": _median([r["llm_at"] for r in scams]),
        "median_detect_s_kw": _median([r["keyword_at"] for r in scams]),
        "latency_s_p50": round(statistics.median(latencies), 2) if latencies else None,
        "latency_s_max": round(max(latencies), 2) if latencies else None,
        "judge_calls": len(latencies),
        "cost_usd": round(cost, 3),
        "cost_per_check_usd": round(cost / len(latencies), 5) if latencies else None,
    }
    print("\n" + json.dumps(summary, indent=2, ensure_ascii=False))
    with open(os.path.join(REC, f"llm_judge_results_{args.model}.json"), "w", encoding="utf-8") as fh:
        json.dump({"summary": summary, "results": results}, fh, ensure_ascii=False, indent=2)


def _fmt(t):
    return "-" if t is None else f"{t:.0f}s"


def _median(xs):
    xs = [x for x in xs if x is not None]
    return statistics.median(xs) if xs else None


if __name__ == "__main__":
    main()
