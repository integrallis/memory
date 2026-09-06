"""Supersession's actual job: same recall, smaller candidate set.

E44 showed current-only and all-values reach gold equally often. That is the recall half. The
precision half is how much smaller the candidate set is when contradictions are resolved -- because
everything reached is context the model must read and might answer from.
"""
import sys
from collections import defaultdict
from ground_truth import parse, key, load_dataset
from super_precision import views, reach

for idx in (0, 1):
    sample = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))[idx]
    claims, _ = parse(sample["context"])
    cur, sup, allv = views(claims)
    ents = set(cur) | {v for s in cur for v in cur[s].values()}
    print(f"\nsample {idx}")
    print(f"  {'hops':6}{'|reach| current':>18}{'|reach| all values':>22}{'reduction':>12}{'recall cur':>12}{'recall all':>12}")
    for hops in (2, 3, 4):
        sc = sa = 0; rc = ra = 0; n = 0
        for q, a in zip(sample["questions"], sample["answers"]):
            gold = key(a[0] if isinstance(a, list) else a)
            hay = key(q)
            seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
            if not seeds: continue
            n += 1
            c = reach(seeds[0], hops, single=cur)
            aset = reach(seeds[0], hops, multi=allv)
            sc += len(c); sa += len(aset)
            hit = lambda S: any(gold == x or (len(gold) > 3 and gold in x) for x in S)
            rc += hit(c); ra += hit(aset)
        print(f"  {hops:<6}{sc/n:>18.1f}{sa/n:>22.1f}{1-sc/max(sa,1):>11.0%}{rc/n:>12.2f}{ra/n:>12.2f}")
