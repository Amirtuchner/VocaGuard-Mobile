"""Cascade evaluation: Haiku screens every check; Opus is asked only when Haiku
is suspicious (is_scam and confidence >= ESCALATE), with a longer window so it
keeps earlier context. Logs every verdict, then scores several alert policies
offline on the same run.

  python ml_training/llm_judge/eval_cascade.py [--only ID_SUBSTR] [--max-checks N]
"""
from __future__ import annotations

import argparse, json, os, statistics, sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
from judge import judge, make_client, MODEL as OPUS, HAIKU, PRICES  # noqa: E402
from eval_judge import load_cases, load_keyword_engine, REC, CHUNK_S, EVERY  # noqa: E402

ESCALATE = 0.5          # log Opus whenever Haiku says scam at >= this
HAIKU_WINDOW_S = 90
OPUS_WINDOW_S = 300


def win(chunks, upto, seconds):
    n = int(seconds // CHUNK_S)
    return "\n".join(chunks[max(0, upto - n):upto])


def cost_of(model, u):
    p_in, p_out, p_cr, p_cw = PRICES[model]
    return (u["in"] * p_in + u["out"] * p_out + u["cache_read"] * p_cr + u["cache_write"] * p_cw) / 1e6


def v_dict(v):
    return v.model_dump(mode="json") if v else None


POLICIES = {
    "haiku>=0.8": lambda h, o: h >= 0.8,
    "haiku>=0.6 & opus>=0.7": lambda h, o: h >= 0.6 and o >= 0.7,
    "haiku>=0.6 & opus>=0.6": lambda h, o: h >= 0.6 and o >= 0.6,
    "haiku>=0.5 & opus>=0.7": lambda h, o: h >= 0.5 and o >= 0.7,
    "haiku>=0.9 | (haiku>=0.6 & opus>=0.7)": lambda h, o: h >= 0.9 or (h >= 0.6 and o >= 0.7),
}


def scam_conf(v):
    return v["confidence"] if v and v["is_scam"] else 0.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--only", default="")
    ap.add_argument("--max-checks", type=int, default=14)
    args = ap.parse_args()

    detect_kw = load_keyword_engine()
    client = make_client()
    runs, lat = [], {HAIKU: [], OPUS: []}
    spend = {HAIKU: 0.0, OPUS: 0.0}

    for case in load_cases():
        if args.only and args.only not in case["id"]:
            continue
        ch = case["chunks"]
        kw_at = next((i * CHUNK_S for i in range(1, len(ch) + 1) if detect_kw(win(ch, i, 90))[0]), None)
        points = sorted(set(list(range(EVERY, len(ch) + 1, EVERY)) + [len(ch)]))[: args.max_checks]
        checks = []
        for i in points:
            hv, hs, hu = judge(client, win(ch, i, HAIKU_WINDOW_S), HAIKU)
            lat[HAIKU].append(hs); spend[HAIKU] += cost_of(HAIKU, hu)
            rec = {"t": i * CHUNK_S, "haiku": v_dict(hv), "opus": None}
            if hv and hv.is_scam and hv.confidence >= ESCALATE:
                ov, os_, ou = judge(client, win(ch, i, OPUS_WINDOW_S), OPUS)
                lat[OPUS].append(os_); spend[OPUS] += cost_of(OPUS, ou)
                rec["opus"] = v_dict(ov)
            checks.append(rec)
        runs.append({"id": case["id"], "kind": case["kind"], "keyword_at": kw_at, "checks": checks})
        esc = sum(c["opus"] is not None for c in checks)
        print(f"{case['id']:32s} {case['kind']:5s} kw={_f(kw_at):>6s} checks={len(checks)} opus_asked={esc}", flush=True)

    # score policies (first check where the policy fires; sticky = alert stays)
    print()
    table = {}
    for name, rule in POLICIES.items():
        caught, fps, times = [], [], []
        for r in runs:
            at = next((c["t"] for c in r["checks"]
                       if rule(scam_conf(c["haiku"]), scam_conf(c["opus"]))), None)
            if r["kind"] == "scam" and at is not None:
                caught.append(r["id"]); times.append(at)
            if r["kind"] == "legit" and at is not None:
                fps.append(r["id"])
        n_scam = sum(r["kind"] == "scam" for r in runs)
        n_legit = sum(r["kind"] == "legit" for r in runs)
        either = sum(1 for r in runs if r["kind"] == "scam" and (r["id"] in caught or r["keyword_at"] is not None))
        table[name] = {"caught": f"{len(caught)}/{n_scam}", "with_keyword": f"{either}/{n_scam}",
                       "false_alarms": f"{len(fps)}/{n_legit}", "fp_ids": fps,
                       "missed": [r["id"] for r in runs if r["kind"] == "scam" and r["id"] not in caught],
                       "median_detect_s": statistics.median(times) if times else None}
        print(f"{name:42s} caught {table[name]['caught']:>5s}  +keyword {table[name]['with_keyword']:>5s}  "
              f"false alarms {table[name]['false_alarms']:>5s} {fps}  median {table[name]['median_detect_s']}s")
    n_checks = len(lat[HAIKU])
    summary = {
        "policies": table,
        "keyword_only": sum(r["keyword_at"] is not None for r in runs if r["kind"] == "scam"),
        "haiku_checks": n_checks, "opus_checks": len(lat[OPUS]),
        "opus_share_of_checks": round(len(lat[OPUS]) / n_checks, 3) if n_checks else None,
        "latency_p50_haiku": round(statistics.median(lat[HAIKU]), 2) if lat[HAIKU] else None,
        "latency_p50_opus": round(statistics.median(lat[OPUS]), 2) if lat[OPUS] else None,
        "cost_haiku": round(spend[HAIKU], 4), "cost_opus": round(spend[OPUS], 4),
        "cost_per_check_blended": round((spend[HAIKU] + spend[OPUS]) / n_checks, 5) if n_checks else None,
    }
    print("\n" + json.dumps({k: v for k, v in summary.items() if k != "policies"}, indent=2))
    with open(os.path.join(REC, "llm_cascade_results.json"), "w", encoding="utf-8") as fh:
        json.dump({"summary": summary, "runs": runs}, fh, ensure_ascii=False, indent=2)


def _f(t):
    return "-" if t is None else f"{t:.0f}s"


if __name__ == "__main__":
    main()
