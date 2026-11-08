"""Merge A2 across shards AND repeats -> one score per (arm, run). Gated on completeness."""
import json, glob, os, re, collections, math, statistics as st

REPO = os.path.normpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
DIRS = [os.path.join(REPO, "memory-bench", "harness", "results", "a2"),
        os.path.join(REPO, "memory-bench", "harness", "results", "a2rep")]
# tag forms: gen-{true|false}-s{i}o{n}          -> run 1
#            gen-{true|false}-r{R}-s{i}o{n}     -> run R
cells = collections.defaultdict(list)
for d in DIRS:
    for f in glob.glob(os.path.join(d, "*.json")):
        if os.path.basename(f).startswith("partial_"): continue
        j = json.load(open(f)); tag = j.get("run_tag","")
        m = re.match(r"gen-(true|false)(?:-r(\d+))?-s(\d+)o(\d+)$", tag)
        if not m: continue
        arm, run, i, n = m.group(1), int(m.group(2) or 1), int(m.group(3)), int(m.group(4))
        cells[(arm, run)].append((i, n, j))

summary = collections.defaultdict(list)
print(f"{'arm':8s} {'run':>3s} {'shards':>8s} {'questions':>10s} {'SubEM':>7s}  config")
print("-"*62)
for (arm, run) in sorted(cells):
    parts = cells[(arm, run)]
    ns = {n for _,n,_ in parts}; idxs = {i for i,_,_ in parts}
    complete = len(ns)==1 and idxs == set(range(1, next(iter(ns))+1))
    sup = {p[2]["server_config"].get("supersede") for p in parts}
    rows = [r for _,_,j in parts for r in j["individual_results"] if "subem" in r]
    ok = complete and sup == {arm}
    score = 100*sum(r["subem"] for r in rows)/len(rows) if rows else float("nan")
    print(f"{arm:8s} {run:3d} {len(parts):3d}/{next(iter(ns)) if ns else '?':<4} {len(rows):10d} "
          f"{score:7.2f}  supersede={sup} {'OK' if ok else '*** INCOMPLETE ***'}")
    if ok: summary[arm].append(score)

print()
for arm in ("true","false"):
    v = summary[arm]
    print(f"supersede={arm:5s} n={len(v)}  mean={st.mean(v):6.2f}  sd={st.stdev(v):.2f}  runs={[round(x,2) for x in v]}")
t, f_ = summary["true"], summary["false"]
d = st.mean(t) - st.mean(f_)
SS = sum((x-st.mean(t))**2 for x in t) + sum((x-st.mean(f_))**2 for x in f_)
df = len(t)+len(f_)-2
sd = math.sqrt(SS/df); se = sd*math.sqrt(1/len(t)+1/len(f_)); tcrit = 2.776  # t(.975, df=4)
print(f"\ndifference (true - false) = {d:+.2f}")
print(f"pooled sd {sd:.2f} (df={df})   SE {se:.2f}   95% CI [{d-tcrit*se:+.2f}, {d+tcrit*se:+.2f}]")
print(f"-> {'CONSISTENT WITH ZERO' if (d-tcrit*se) < 0 < (d+tcrit*se) else 'EXCLUDES ZERO'}")
