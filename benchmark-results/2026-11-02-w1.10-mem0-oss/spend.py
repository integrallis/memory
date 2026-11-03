"""Every hosted call this record made, by caller and host, from the committed usage logs: OpenRouter's
billed cost per call (usage.cost) for gpt-oss-120b, OpenAI's tokens at prices.json for gpt-5."""
import collections, gzip, json, os
here = os.path.dirname(os.path.abspath(__file__))
raw = os.path.join(here, "raw")
p = json.load(open(os.path.join(here, "prices.json")))["gpt-5-2025-08-07"]
rows = [json.loads(l) for l in open(os.path.join(raw, "stage1-gptoss-partial/usage-openai.jsonl")) if l.strip()]
by = collections.defaultdict(lambda: [0, 0.0])
for r in rows:
    usd = ((r["prompt"] - (r["cached"] or 0)) * p["input"] + (r["cached"] or 0) * p["cached_input"] + r["completion"] * p["output"]) / 1e6
    by[r["tag"]][0] += 1; by[r["tag"]][1] += usd
print("OpenAI gpt-5 (tokens x published rates):")
for tag, (n, usd) in sorted(by.items()):
    print(f"  {tag}: {n} calls, ${usd:.2f}")
print(f"  total: {sum(v[0] for v in by.values())} calls, ${sum(v[1] for v in by.values()):.2f}")
g = [json.loads(l) for l in gzip.open(os.path.join(raw, "stage1-gptoss-partial/usage-gptoss.jsonl.gz"), "rt") if l.strip()]
hosts = collections.Counter(r.get("provider") for r in g)
print(f"OpenRouter gpt-oss-120b (billed): {len(g)} calls, ${sum(r.get('cost_usd') or 0 for r in g):.2f}, "
      f"retries {sum(r.get('retries', 0) for r in g)}, hosts {dict(hosts)}")
