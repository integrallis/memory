"""The ceiling and supersession's effect across every FactConsolidation sample.

Small and many before big: eight samples spanning two hop types and four context lengths, parsed
exactly, no model. Generalises E43/E44 beyond the two samples they were measured on.
"""
import warnings; warnings.filterwarnings("ignore")
from ground_truth import parse, key, load_dataset
from super_precision import views, reach

split = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
print(f"{'sample':8}{'source':22}{'claims':>8}{'corrected':>11}{'noseed':>8}"
      f"{'ceil@2':>8}{'ceil@3':>8}{'ceil@4':>8}{'set cur':>9}{'set all':>9}{'cut':>6}")
agg = []
for idx, sample in enumerate(split):
    meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
    src = (meta.get("source") or "?").replace("factconsolidation_", "")
    claims, unmatched = parse(sample["context"])
    if not claims:
        continue
    cur, sup, allv = views(claims)
    corrected = sum(1 for s in allv for p in allv[s] if len(allv[s][p]) > 1)
    ents = set(cur) | {v for s in cur for v in cur[s].values()}
    ceil = {2: 0, 3: 0, 4: 0}; sc = sa = 0; n = 0; noseed = 0
    for q, a in zip(sample["questions"], sample["answers"]):
        gold = key(a[0] if isinstance(a, list) else a)
        hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds:
            noseed += 1
            continue
        n += 1
        for h in (2, 3, 4):
            if any(gold == x or (len(gold) > 3 and gold in x) for x in reach(seeds[0], h, single=cur)):
                ceil[h] += 1
        sc += len(reach(seeds[0], 3, single=cur))
        sa += len(reach(seeds[0], 3, multi=allv))
    total = len(sample["questions"])
    cut = 1 - sc / max(sa, 1)
    print(f"{idx:<8}{src:22}{len(claims):>8}{corrected:>11}{noseed/total:>8.0%}"
          f"{ceil[2]/total:>8.2f}{ceil[3]/total:>8.2f}{ceil[4]/total:>8.2f}"
          f"{sc/max(n,1):>9.1f}{sa/max(n,1):>9.1f}{cut:>6.0%}")
    agg.append((ceil[3] / total, cut))
if agg:
    print(f"\n  mean ceiling@3 across samples: {sum(a for a,_ in agg)/len(agg):.2f}")
    print(f"  mean candidate-set reduction : {sum(c for _,c in agg)/len(agg):.0%}")
