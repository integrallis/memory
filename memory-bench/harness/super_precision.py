"""Does the gold answer follow the CURRENT value or a SUPERSEDED one?

Never actually asked. Every measurement so far has been reachability, which is a recall metric and
structurally cannot see what supersession does (E44: current-only and all-values reach gold equally
often). Supersession buys precision, so it has to be measured against a precision question.

Three views over the same exactly-parsed claims:
  current    - latest statement per (subject, predicate)   <- what supersession produces
  superseded - the value that was later corrected away     <- what ignoring ordering might follow
  all        - every value ever asserted                   <- no resolution at all
"""
import sys
from collections import defaultdict
from ground_truth import parse, key, load_dataset


def views(claims):
    bykey = defaultdict(list)
    for pos, s, p, o in claims:
        bykey[(s, p)].append((pos, o))
    current, superseded, allv = defaultdict(dict), defaultdict(lambda: defaultdict(set)), \
        defaultdict(lambda: defaultdict(set))
    for (s, p), vals in bykey.items():
        vals.sort()
        current[s][p] = vals[-1][1]
        for _, o in vals[:-1]:
            superseded[s][p].add(o)
        for _, o in vals:
            allv[s][p].add(o)
    return current, superseded, allv


def reach(seed, hops, single=None, multi=None):
    frontier, seen = {seed}, {seed}
    for _ in range(hops):
        nxt = set()
        for node in frontier:
            if single is not None:
                nxt |= set((single.get(node) or {}).values())
            if multi is not None:
                for vs in (multi.get(node) or {}).values():
                    nxt |= set(vs)
        nxt -= seen
        seen |= nxt
        frontier = nxt
    return seen - {seed}


HOPS = 3
for idx in (0, 1):
    sample = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))[idx]
    claims, _ = parse(sample["context"])
    cur, sup, allv = views(claims)
    ents = set(cur) | {v for s in cur for v in cur[s].values()}
    only_cur = only_sup = both = neither = 0
    for q, a in zip(sample["questions"], sample["answers"]):
        gold = key(a[0] if isinstance(a, list) else a)
        hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds:
            continue
        hit = lambda S: any(gold == n or (len(gold) > 3 and gold in n) for n in S)
        c = hit(reach(seeds[0], HOPS, single=cur))
        # Superseded view: start from current, but allow superseded values as alternatives.
        s_ = hit(reach(seeds[0], HOPS, single=cur, multi=sup))
        if c and not (s_ and not c): both_ = False
        if c and s_: both += 1
        elif c: only_cur += 1
        elif s_: only_sup += 1
        else: neither += 1
    n = only_cur + only_sup + both + neither
    print(f"\nsample {idx} (n={n} seeded questions, {HOPS} hops)")
    print(f"  gold reached ONLY by following current values   : {only_cur:3}  = {only_cur/n:.2f}")
    print(f"  gold reached ONLY when superseded values allowed: {only_sup:3}  = {only_sup/n:.2f}")
    print(f"  reached either way                              : {both:3}  = {both/n:.2f}")
    print(f"  not reached at all                              : {neither:3}  = {neither/n:.2f}")
