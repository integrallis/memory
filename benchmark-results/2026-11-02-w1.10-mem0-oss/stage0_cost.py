"""Stage 0 (#81): token cost per question from the pilot's usage log, priced at the rates in
prices.json (read from OpenAI's model page on the date recorded there). Prints the projection to
the 500 LongMemEval-S questions. No accuracy is read or printed: the pilot is not a result."""
import json, os, sys
here = os.path.dirname(os.path.abspath(__file__))
prices = json.load(open(os.path.join(here, "prices.json")))
rows = [json.loads(l) for l in open(os.path.join(here, "raw/stage0-pilot-ccx33/usage.jsonl"))]
questions = 6
for tag in sorted({r["tag"] for r in rows}):
    s = [r for r in rows if r["tag"] == tag]
    model = {r["model_served"] for r in s}
    p = prices[next(iter(model))] if len(model) == 1 else None
    prompt = sum(r["prompt"] for r in s); cached = sum(r["cached"] or 0 for r in s); out = sum(r["completion"] for r in s)
    usd = ((prompt - cached) * p["input"] + cached * p["cached_input"] + out * p["output"]) / 1e6
    print(f"{tag}: {len(s)} calls, model {sorted(model)}, prompt {prompt:,} (cached {cached:,}), completion {out:,}, "
          f"mean latency {sum(r['latency_s'] for r in s)/len(s):.1f} s, cost ${usd:.2f}, per question ${usd/questions:.2f}, "
          f"x500 ${usd/questions*500:,.0f}")
