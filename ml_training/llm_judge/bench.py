"""VocaGuard detection bench (2026-12-13).

Runs every test case through the keyword engine (server/scam_detector.py) and the
LLM judge (server/llm_judge.py — the exact live prompt and models), check by check
as a live call would, logs every score, then scores alert policies offline:
detection rate on scams, false alarms on legit calls, and how far into the call the
alert comes.

Cases: real scam transcripts (real_recordings/), legit_cases.json, family_cases.json
(all speaker-mixed) and dialog_cases.json (two-sided, rendered mixed or labelled).

  python bench.py [--labels] [--context] [--only SUBSTR] [--out results.json]
      --labels   dialog cases get CALLER:/USER: labels (live: split recording)
      --context  pass caller context to the judge (live: hidden/intl/contacts/spread)

Costs real API money (~$2-4 per full run). Needs ANTHROPIC_API_KEY.
"""
from __future__ import annotations

import argparse, glob, json, os, re, statistics, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
SERVER = os.environ.get("VG_SERVER_DIR", os.path.join(ROOT, "server"))
sys.path.insert(0, SERVER)
sys.path.insert(0, HERE)
import types  # noqa: E402
sys.modules.setdefault("audioop", types.ModuleType("audioop"))   # gone in Python 3.13; text-only here
import llm_judge  # noqa: E402  (server/llm_judge.py: live prompt, models, cascade)
from eval_judge import load_keyword_engine  # noqa: E402

REC = os.path.join(ROOT, "ml_training", "real_recordings")
CHUNK_S = 8.0          # one transcript chunk ≈ 8 s of call
HAIKU_WINDOW = 11      # chunks ≈ 90 s (live short window)
OPUS_WINDOW = 38       # chunks ≈ 300 s (live long window)
ESCALATE_LOG = 0.5     # ask Opus whenever Haiku >= this, so policies can be compared
MAX_CHECKS = 14        # per case; long real calls are sampled evenly


def load_cases(labels: bool):
    cases = []
    for path in sorted(glob.glob(os.path.join(REC, "[0-9][0-9].txt"))):
        words = open(path, encoding="utf-8").read().split("\n\n", 1)[-1].split()
        cases.append({"id": "real_" + os.path.basename(path)[:-4], "kind": "scam",
                      "chunks": [" ".join(words[i:i + 22]) for i in range(0, len(words), 22)]})
    for path in sorted(glob.glob(os.path.join(REC, "*.chunks.txt"))):
        chunks = [m.group(1) for line in open(path, encoding="utf-8")
                  if (m := re.match(r"\[\s*[\d.]+s\]\s?(.*)", line)) and m.group(1).strip()]
        cases.append({"id": "real_" + os.path.basename(path).split(".")[0], "kind": "scam", "chunks": chunks})
    for c in json.load(open(os.path.join(HERE, "legit_cases.json"), encoding="utf-8")):
        cases.append({"id": "legit_" + c["id"], "kind": "legit", "chunks": c["chunks"]})
    for c in json.load(open(os.path.join(HERE, "family_cases.json"), encoding="utf-8")):
        cases.append({"id": c["id"], "kind": c["kind"], "chunks": c["chunks"]})
    for c in json.load(open(os.path.join(HERE, "dialog_cases.json"), encoding="utf-8")):
        tag = {"C": "CALLER: ", "U": "USER: "}
        chunks = [(tag[who] if labels else "") + text for who, text in c["turns"]]
        cases.append({"id": c["id"], "kind": c["kind"], "chunks": chunks, "labelled": labels,
                      "context": c.get("context", "")})
    return cases


def run(args):
    detect_kw = load_keyword_engine()
    client = llm_judge.make_client()
    results, spent = [], 0.0
    for case in load_cases(args.labels):
        if args.only and args.only not in case["id"]:
            continue
        ch, checks = case["chunks"], []
        ctx = (case.get("context") or "Caller is not in the user's contacts.") if args.context else ""
        stride = max(1, -(-len(ch) // MAX_CHECKS))   # cap API calls on long real calls
        points = list(range(stride, len(ch) + 1, stride))
        if points[-1] != len(ch):
            points.append(len(ch))
        for upto in points:
            short = "\n".join(ch[max(0, upto - HAIKU_WINDOW):upto])
            long_ = "\n".join(ch[max(0, upto - OPUS_WINDOW):upto])
            kw = bool(detect_kw(short)[0])
            hv, hs, hu = llm_judge.judge(client, short, llm_judge.HAIKU, context=ctx,
                                         labelled=case.get("labelled", False))
            spent += llm_judge.cost(llm_judge.HAIKU, hu)
            h = llm_judge._scam_conf(hv)
            o = None
            if h >= ESCALATE_LOG:
                ov, os_, ou = llm_judge.judge(client, long_, llm_judge.MODEL, context=ctx,
                                              labelled=case.get("labelled", False))
                spent += llm_judge.cost(llm_judge.MODEL, ou)
                o = llm_judge._scam_conf(ov)
            checks.append({"t": upto * CHUNK_S, "kw": kw, "haiku": h, "opus": o, "hs": round(hs, 2)})
        results.append({"id": case["id"], "kind": case["kind"], "checks": checks})
        print(f"{case['id']:<45} {case['kind']:<5} "
              + " ".join(f"{c['haiku']:.1f}" + ("" if c["opus"] is None else f"/{c['opus']:.1f}")
                         + ("k" if c["kw"] else "") for c in checks), flush=True)
    print(f"API cost this run: ${spent:.2f}")
    return results


POLICIES = {
    # live today: keyword engine OR Haiku>=0.9 OR (Haiku>=0.6 and Opus>=0.7)
    "live":            lambda c: c["kw"] or c["haiku"] >= 0.9 or (c["haiku"] >= 0.6 and (c["opus"] or 0) >= 0.7),
    "early haiku>=0.7": lambda c: c["haiku"] >= 0.7,
    "early haiku>=0.8": lambda c: c["haiku"] >= 0.8,
    "early haiku>=0.85": lambda c: c["haiku"] >= 0.85,
}


def score(results):
    print()
    for name, pol in POLICIES.items():
        hit, fa, times = 0, [], []
        scams = [r for r in results if r["kind"] == "scam"]
        legit = [r for r in results if r["kind"] == "legit"]
        for r in results:
            first = next((c["t"] for c in r["checks"] if pol(c)), None)
            if r["kind"] == "scam" and first is not None:
                hit += 1
                times.append(first)
            if r["kind"] == "legit" and first is not None:
                fa.append(r["id"])
        med = f"{statistics.median(times):.0f}s" if times else "-"
        print(f"{name:<20} scams caught {hit}/{len(scams)}   false alarms {len(fa)}/{len(legit)}   "
              f"median alert at {med}   " + (f"FA: {', '.join(fa)}" if fa else ""))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--labels", action="store_true")
    ap.add_argument("--context", action="store_true")
    ap.add_argument("--only", default="")
    ap.add_argument("--out", default="")
    ap.add_argument("--rescore", default="", help="score a saved results file, no API calls")
    args = ap.parse_args()
    if args.rescore:
        score(json.load(open(args.rescore, encoding="utf-8")))
        return
    results = run(args)
    if args.out:
        json.dump(results, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    score(results)


if __name__ == "__main__":
    main()
