"""Shallow trunk + query-time walk, against deep trunks and walk alone.

A deep trunk takes everything within d hops of its anchor: a neighbourhood, decided at write time
with no query. A walk follows paths and can be budgeted and ranked, using a depth the question
itself implies. The hypothesis is that the two compose -- a shallow dense unit for the local facts,
extended only along the chain the question asks for -- and deliver the same answer in less context.

Reachability alone cannot separate them (both cover the same entity set at the same depth), so the
measure is gold reached AND claims delivered.
"""
import warnings; warnings.filterwarnings("ignore")
from collections import defaultdict
from ground_truth import parse, key, load_dataset, PATTERNS
import re

CUES = {}
for pattern, _si, predicate, _oi in PATTERNS:
    CUES.setdefault(predicate, set()).update(
        w for w in re.findall(r"[a-z]{4,}", pattern.lower()) if w not in {"true", "where", "which"})
CUES["citizen"] |= {"citizenship"}; CUES["birth-city"] |= {"birthplace", "born"}
CUES["death-city"] |= {"died", "death"}


def depth_for(question, cap=4):
    hay = key(question)
    named = sum(1 for _p, c in CUES.items() if any(x in hay for x in c))
    return max(2, min(cap, named + 1))


def neighbourhood_claims(fwd, anchor, hops):
    """Everything within `hops` -- what a trunk of that depth holds."""
    seen, frontier, out = {anchor}, {anchor}, []
    for _ in range(hops):
        nxt = set()
        for n in frontier:
            for p, o in fwd.get(n, []):
                out.append((n, p, o))
                if o not in seen:
                    nxt.add(o)
        seen |= nxt; frontier = nxt
        if not frontier:
            break
    return out


def ranked_paths(fwd, anchor, hops, max_paths):
    """Paths from the anchor, shortest first, capped -- what a budgeted walk returns."""
    paths, frontier = [], [[(anchor, None, anchor)]]
    for _ in range(hops):
        nxt = []
        for path in frontier:
            node = path[-1][2]
            for p, o in fwd.get(node, []):
                if any(step[2] == o for step in path):
                    continue
                extended = path + [(node, p, o)]
                paths.append(extended)
                nxt.append(extended)
                if len(paths) >= max_paths:
                    return paths
        frontier = nxt
        if not frontier:
            break
    return paths


for idx in (0, 1, 2, 4, 6):
    sample = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))[idx]
    meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
    src = (meta.get("source") or "?").replace("factconsolidation_", "")
    claims, _ = parse(sample["context"])
    fwd = defaultdict(list)
    for _pos, s, p, o in claims:
        fwd[s].append((p, o))
    ents = set(fwd) | {o for v in fwd.values() for _p, o in v}

    arms = {"trunk d=3": [0, 0], "trunk d=4": [0, 0], "shallow+walk": [0, 0]}
    n = 0
    for q, a in zip(sample["questions"], sample["answers"]):
        gold = key(a[0] if isinstance(a, list) else a); hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds:
            continue
        n += 1
        d = depth_for(q)
        hit = lambda cl: any(gold == o or (len(gold) > 3 and gold in o) for _s, _p, o in cl)

        for name, cl in (
            ("trunk d=3", neighbourhood_claims(fwd, seeds[0], 3)),
            ("trunk d=4", neighbourhood_claims(fwd, seeds[0], 4)),
        ):
            arms[name][0] += hit(cl); arms[name][1] += len(cl)

        # Shallow trunk for the local facts, plus a budgeted walk to the depth the question implies.
        shallow = neighbourhood_claims(fwd, seeds[0], 1)
        walked = [step for path in ranked_paths(fwd, seeds[0], d, 24) for step in path[1:]]
        combined = list({(s, p, o) for s, p, o in shallow + walked})
        arms["shallow+walk"][0] += hit(combined); arms["shallow+walk"][1] += len(combined)

    print(f"\n{src}  (n={n})")
    for name, (h, sz) in arms.items():
        print(f"  {name:14} gold {h/n:.2f}   claims delivered {sz/n:6.1f}")
