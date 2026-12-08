"""Early-detection eval for the LLM judge (2026-12-08).

Feeds each case one chunk at a time (one chunk ~ 5 s of speech, like Chirp
streaming partials) through llm_judge.cascade(), exactly as live calls do, and
records the first chunk that alerts. Compares several llm_judge.py versions
(e.g. the deployed prompt vs. a candidate) on the same cases.

  python eval_family.py --key KEYFILE --judge old=/path/llm_judge.py --judge new=/path/llm_judge_new.py \
      CASES.json [CASES.json ...]

Scam cases stop at the first alert (cost); legit cases run every chunk.
"""
import argparse, importlib.util, json, sys, time

CHUNK_S = 5


def load_judge(name, path):
    spec = importlib.util.spec_from_file_location(f"llm_judge_{name}", path)
    mod = importlib.util.module_from_spec(spec)
    sys.modules[spec.name] = mod   # pydantic resolves the postponed annotations via sys.modules
    spec.loader.exec_module(mod)
    return mod


def cost(mod, r):
    usd = 0.0
    for key, model in (("haiku", mod.HAIKU), ("opus", mod.MODEL)):
        if r.get(key):
            u = r[key]["usage"]
            p_in, p_out, p_cr, p_cw = mod.PRICES[model]
            usd += (u["in"] * p_in + u["out"] * p_out + u["cache_read"] * p_cr + u["cache_write"] * p_cw) / 1e6
    return usd


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True)
    ap.add_argument("--judge", action="append", required=True, help="name=path/to/llm_judge.py")
    ap.add_argument("cases", nargs="+")
    args = ap.parse_args()

    import anthropic
    client = anthropic.Anthropic(api_key=open(args.key).read().strip())
    judges = [(n, load_judge(n, p)) for n, p in (j.split("=", 1) for j in args.judge)]
    cases = []
    for path in args.cases:
        for c in json.load(open(path, encoding="utf-8")):
            cases.append({"id": c["id"], "kind": c.get("kind", "legit"), "chunks": c["chunks"]})

    results = {n: {} for n, _ in judges}
    spend = {n: 0.0 for n, _ in judges}
    for case in cases:
        line = [f"{case['id'][:44]:44s} {case['kind']:5s}"]
        for name, mod in judges:
            first, trace = None, []
            for i in range(1, len(case["chunks"]) + 1):
                text = " ".join(case["chunks"][:i])
                for attempt in range(3):
                    try:
                        r = mod.cascade(client, text, text)
                        break
                    except anthropic.APIStatusError:
                        time.sleep(3)
                else:
                    r = {"alert": False, "haiku": None, "opus": None}
                spend[name] += cost(mod, r)
                h = r["haiku"]["conf"] if r.get("haiku") else 0.0
                o = r["opus"]["conf"] if r.get("opus") else None
                trace.append(f"{h:.2f}" + (f"/{o:.2f}" if o is not None else ""))
                if r["alert"] and first is None:
                    first = i * CHUNK_S
                    if case["kind"] == "scam":
                        break
            results[name][case["id"]] = {"kind": case["kind"], "first_alert_s": first, "trace": trace}
            line.append(f"{name}: {('-' if first is None else str(first) + 's'):>5s} [{' '.join(trace)}]")
        print("  ".join(line), flush=True)

    print()
    for name, _ in judges:
        r = results[name]
        scams = [v for v in r.values() if v["kind"] == "scam"]
        legit = {k: v for k, v in r.items() if v["kind"] == "legit"}
        times = sorted(v["first_alert_s"] for v in scams if v["first_alert_s"] is not None)
        fps = [k for k, v in legit.items() if v["first_alert_s"] is not None]
        med = times[len(times) // 2] if times else None
        print(f"{name}: caught {len(times)}/{len(scams)}  median first alert {med}s  "
              f"times {times}  false alarms {len(fps)}/{len(legit)} {fps}  cost ${spend[name]:.3f}")


if __name__ == "__main__":
    main()
