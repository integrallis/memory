"""Definitive campaign results, re-derived from every archived result file. No recalled numbers."""
import json, glob, os, re, collections, statistics as st, math

ROOTS = ["/Users/briansam-bodden/Code/java-ai/projects/memory/benchmark-results/2026-09-sota-campaign/raw",
         "/Users/briansam-bodden/Code/java-ai/projects/memory/memory-bench/harness/results"]

def score(d):
    if "individual_results" in d:
        rs = [r["subem"] for r in d["individual_results"] if "subem" in r]
        return (100*sum(rs)/len(rs), len(rs)) if rs else (None, 0)
    if "overall" in d:
        return d["overall"].get("subem"), d["overall"].get("n")
    return None, 0

runs = {}                       # run_tag -> (score, n, prompt, cfg)
for root in ROOTS:
    for f in glob.glob(os.path.join(root, "**", "*.json"), recursive=True):
        b = os.path.basename(f)
        if b.startswith("partial_"): continue
        try: d = json.load(open(f))
        except Exception: continue
        cfg = d.get("config") or {}
        tag = d.get("run_tag") or cfg.get("run_tag") or b
        s, n = score(d)
        if s is None or not n or n < 100: continue
        sc = d.get("server_config") or {}
        runs.setdefault(tag, (s, n, cfg.get("prompt"), sc.get("supersede"), sc.get("lastWriteWins"),
                              cfg.get("model") or cfg.get("hippo_llm")))

def agg(pred, label):
    v = [(t, *runs[t]) for t in runs if pred(t)]
    if not v: return None
    sc = [x[1] for x in v]
    m = st.mean(sc); sd = st.stdev(sc) if len(sc) > 1 else None
    return (label, m, sd, len(sc), sorted(round(x,2) for x in sc))

ARMS = [
 (lambda t: t.startswith("ours-bench"),                    "CANTOR, benchmark prompt"),
 (lambda t: t.startswith("decisive-armA"),                 "CANTOR, deployable prompt"),
 (lambda t: re.match(r"lww-r\d$", t),                      "Last-write-wins"),
 (lambda t: t.startswith("bridge-cantor-newjar"),          "CANTOR, second host (bridge)"),
 (lambda t: t.startswith("decisive-armB"),                 "CANTOR without adjudication"),
 (lambda t: t.startswith("armC-chunks"),                   "Plain chunk retrieval"),
 (lambda t: t.startswith("hippo-") and "bench" not in t and "diag" not in t and "stock" not in t and "cap8k" not in t,
                                                            "HippoRAG-v2, deployable"),
 (lambda t: t == "hippo-cfg-bench",                        "HippoRAG-v2, benchmark prompt"),
 (lambda t: t.startswith("lc-production-example"),         "Long context gpt-4.1-mini, deployable"),
 (lambda t: t.startswith("lc-bench"),                      "Long context gpt-4.1-mini, benchmark"),
 (lambda t: t.startswith("gpt5mini-longcontext"),          "Long context gpt-5-mini, deployable*"),

 (lambda t: t.startswith("a10-nocanon"),                   "CANTOR, canonicalisation off (2 samples)"),
]
print("CONFLICT_RESOLUTION\n" + "="*78)
print(f"{'arm':46s} {'mean':>7s} {'sd':>6s} {'n':>3s}")
for p, l in ARMS:
    r = agg(p, l)
    if r: print(f"{r[0]:46s} {r[1]:7.2f} {(f'{r[2]:.2f}' if r[2] else '  --'):>6s} {r[3]:3d}")

# gpt-5-mini benchmark prompt was run one process PER SAMPLE, so its 8 files are 8 samples of a
# single run, not 8 replicates. The arm score is the mean over samples (800 questions); a standard
# deviation across samples is a spread of task difficulty, not an error bar, and is not printed.
g5=[runs[t][0] for t in runs if t.startswith("g5bench-") or t=="g5-bench-sh6k"]
if g5:
    print(f"{'Long context gpt-5-mini, benchmark*':46s} {st.mean(g5):7.2f} {'  --':>6s} {1:3d}"
          f"   (8 samples x 100 q, single run)")

print("\nACCURATE_RETRIEVAL (A2 generality)\n" + "="*78)
a2 = collections.defaultdict(list)
for t,(s,n,*_) in runs.items():
    m = re.match(r"gen-(true|false)(?:-r(\d+))?-s(\d+)o(\d+)$", t)
    if m: a2[(m.group(1), int(m.group(2) or 1))].append((int(m.group(3)), s, n))
merged = collections.defaultdict(list)
for (arm, run), parts in a2.items():
    tot = sum(s*n for _, s, n in parts); N = sum(n for _, _, n in parts)
    merged[arm].append(tot/N)
for arm in ("true","false"):
    v = merged[arm]
    print(f"  supersede={arm:5s} mean={st.mean(v):6.2f} sd={st.stdev(v):.2f} n={len(v)} runs={[round(x,2) for x in v]}")
t_, f_ = merged["true"], merged["false"]
d = st.mean(t_)-st.mean(f_)
SS = sum((x-st.mean(t_))**2 for x in t_)+sum((x-st.mean(f_))**2 for x in f_)
sd = math.sqrt(SS/(len(t_)+len(f_)-2)); se = sd*math.sqrt(1/len(t_)+1/len(f_))
print(f"  difference {d:+.2f}  95% CI [{d-2.776*se:+.2f}, {d+2.776*se:+.2f}]")
print(f"\n* gpt-5-mini arms received 2048 answer tokens, not 10. Not budget-matched.")
print(f"\ntotal completed runs archived: {len(runs)}")
