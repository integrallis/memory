"""Should hop depth come from the question instead of a config file?

Today it is static: one graphHops for every query. The ceiling data suggests that is wrong in both
directions -- single-hop ceilings are flat across 2/3/4 hops, so extra depth is pure noise there,
while multi-hop ceilings keep climbing.

A question names its own relations. "The country of citizenship of the spouse of the author of X"
names three, and that count IS the depth. Derived here with no model, from the same templates used
to parse the corpus, so the question side and the claim side share a vocabulary by construction.
"""
import warnings; warnings.filterwarnings("ignore")
import re
from ground_truth import parse, key, load_dataset, PATTERNS
from super_precision import views, reach

# Question-side cue for each predicate, taken from the template that produces it.
CUES = {}
for pattern, _si, predicate, _oi in PATTERNS:
    words = re.findall(r"[a-z]{4,}", pattern.lower())
    drop = {"true", "where", "which"}
    CUES.setdefault(predicate, set()).update(w for w in words if w not in drop)
CUES["citizen"] |= {"citizenship"}
CUES["birth-city"] |= {"birthplace", "born"}
CUES["death-city"] |= {"died", "death"}
CUES["continent"] |= {"continent"}
CUES["sport"] |= {"sport"}
CUES["religion"] |= {"religion"}
CUES["capital"] |= {"capital"}


def named_relations(question):
    hay = key(question)
    return sum(1 for _p, cues in CUES.items() if any(c in hay for c in cues))


split = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
def VARIANTS(named):
    """Depth policies to compare. `named` is how many relations the question itself names."""
    return [
        ("named",   max(1, min(4, named))),        # take the count literally
        ("named+1", max(2, min(4, named + 1))),    # allow one unnamed hop (an inverse edge)
        ("cap3",    max(2, min(3, named))),        # shrink simple questions only, never grow
    ]

TOT = {name: {"r":0,"s":0} for name,_ in VARIANTS(1)}
hdr = f"{'source':12}{'named':>11}{'fixed3 r':>9}{'set':>7}"
for name,_ in VARIANTS(1): hdr += f"{name+' r':>9}{'set':>7}"
print(hdr)
tot = {"fr":0,"fs":0,"dr":0,"ds":0,"n":0}
for idx, sample in enumerate(split):
    meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
    src = (meta.get("source") or "?").replace("factconsolidation_", "")
    claims, _ = parse(sample["context"])
    if not claims: continue
    cur, _sup, _all = views(claims)
    ents = set(cur) | {v for s in cur for v in cur[s].values()}
    fr=fs=n=0; named_total=0
    V = {name: {"r":0,"s":0} for name,_ in VARIANTS(1)}
    for q, a in zip(sample["questions"], sample["answers"]):
        gold = key(a[0] if isinstance(a, list) else a)
        hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds: continue
        n += 1
        named = named_relations(q)
        named_total += named
        hit = lambda S: any(gold == x or (len(gold) > 3 and gold in x) for x in S)
        f = reach(seeds[0], 3, single=cur)
        fr += hit(f); fs += len(f)
        for name, depth in VARIANTS(named):
            r = reach(seeds[0], depth, single=cur)
            V[name]["r"] += hit(r); V[name]["s"] += len(r)
    if not n: continue
    row = f"{src:12}{named_total/n:>11.1f}{fr/n:>9.2f}{fs/n:>7.1f}"
    for name,_ in VARIANTS(1):
        row += f"{V[name]['r']/n:>9.2f}{V[name]['s']/n:>7.1f}"
        TOT[name]["r"] += V[name]["r"]; TOT[name]["s"] += V[name]["s"]
    print(row)
    tot["fr"]+=fr; tot["fs"]+=fs; tot["n"]+=n
n = tot["n"]
print(f"\n  overall  fixed-3 : recall {tot['fr']/n:.3f}  set {tot['fs']/n:.2f}")
for name,_ in VARIANTS(1):
    r, sz = TOT[name]["r"]/n, TOT[name]["s"]/n
    print(f"           {name:8}: recall {r:.3f}  set {sz:.2f}"
          f"   ({1-sz/(tot['fs']/n):+.0%} set, {r-tot['fr']/n:+.3f} recall)")
