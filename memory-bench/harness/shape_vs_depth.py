"""Is the win from the SHAPE (trunk vs walk) or just from the DEPTH?

Every result so far that looked like "trunk beats walk" or "walk beats trunk" has also differed in
depth. Holding depth equal at the value the question implies separates the two.
"""
import warnings; warnings.filterwarnings("ignore")
import re
from collections import defaultdict
from ground_truth import parse, key, load_dataset, PATTERNS

CUES = {}
for pattern, _si, predicate, _oi in PATTERNS:
    CUES.setdefault(predicate, set()).update(
        w for w in re.findall(r"[a-z]{4,}", pattern.lower()) if w not in {"true", "where", "which"})
CUES["citizen"] |= {"citizenship"}; CUES["birth-city"] |= {"birthplace", "born"}
CUES["death-city"] |= {"died", "death"}


def depth_for(q, cap=4):
    hay = key(q)
    return max(2, min(cap, sum(1 for _p, c in CUES.items() if any(x in hay for x in c)) + 1))


def hood(fwd, anchor, hops):
    seen, frontier, out = {anchor}, {anchor}, []
    for _ in range(hops):
        nxt = set()
        for n in frontier:
            for p, o in fwd.get(n, []):
                out.append((n, p, o))
                if o not in seen: nxt.add(o)
        seen |= nxt; frontier = nxt
        if not frontier: break
    return out


def paths(fwd, anchor, hops, cap):
    got, frontier = [], [[(anchor, None, anchor)]]
    for _ in range(hops):
        nxt = []
        for path in frontier:
            node = path[-1][2]
            for p, o in fwd.get(node, []):
                if any(s[2] == o for s in path): continue
                ext = path + [(node, p, o)]
                got.append(ext); nxt.append(ext)
                if len(got) >= cap: return got
        frontier = nxt
        if not frontier: break
    return got


split = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
print(f"{'source':10}{'depth':>7}{'TRUNK@depth':>22}{'WALK@depth':>20}")
print(f"{'':10}{'':7}{'gold':>10}{'claims':>12}{'gold':>10}{'claims':>10}")
agg = defaultdict(float)
for idx in (0, 1, 2, 3, 4, 5, 6, 7):
    sample = split[idx]
    meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
    src = (meta.get("source") or "?").replace("factconsolidation_", "")
    claims, _ = parse(sample["context"])
    fwd = defaultdict(list)
    for _p2, s, p, o in claims: fwd[s].append((p, o))
    ents = set(fwd) | {o for v in fwd.values() for _p, o in v}
    th = tc = wh = wc = n = 0; dsum = 0
    for q, a in zip(sample["questions"], sample["answers"]):
        gold = key(a[0] if isinstance(a, list) else a); hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds: continue
        n += 1; d = depth_for(q); dsum += d
        hit = lambda cl: any(gold == o or (len(gold) > 3 and gold in o) for _s, _p, o in cl)
        t = hood(fwd, seeds[0], d)
        w = list({(s, p, o) for pth in paths(fwd, seeds[0], d, 24) for s, p, o in pth[1:]})
        th += hit(t); tc += len(t); wh += hit(w); wc += len(w)
    print(f"{src:10}{dsum/n:>7.1f}{th/n:>10.2f}{tc/n:>12.1f}{wh/n:>10.2f}{wc/n:>10.1f}")
    agg["th"]+=th; agg["tc"]+=tc; agg["wh"]+=wh; agg["wc"]+=wc; agg["n"]+=n
n = agg["n"]
print(f"\n  overall  TRUNK@depth gold {agg['th']/n:.3f}  claims {agg['tc']/n:.1f}")
print(f"           WALK @depth gold {agg['wh']/n:.3f}  claims {agg['wc']/n:.1f}")
