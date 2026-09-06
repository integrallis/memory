"""The same claims, rendered two ways: how many tokens does each cost?

At equal depth a trunk and a walk cover the same claims (shape_vs_depth). So the trunk's remaining
argument is not what it retrieves but how it renders: grouped per property, entity named once,
against a list of standalone evidence sentences. That is a token question, and tokens are what the
context budget is actually spent in.
"""
import warnings; warnings.filterwarnings("ignore")
import re
from collections import defaultdict
import tiktoken
from ground_truth import parse, key, load_dataset

tok = tiktoken.encoding_for_model("gpt-4o-mini")


def narrate(anchor, claims):
    """Trunk rendering: one header, grouped by subject+predicate, values inline."""
    by = defaultdict(list)
    for s, p, o in claims:
        by[(s, p)].append(o)
    lines = [f"{anchor} — " + ", ".join(sorted({p for _s, p in by}))]
    for (s, p), vals in by.items():
        prefix = "" if s == anchor else f"{s} "
        lines.append(f"  {prefix}{p}: " + ", then ".join(vals))
    return "\n".join(lines)


def evidence(claims):
    """Walk rendering: each claim as its own retrieved record, as the harness sends them."""
    return "\n\n".join(f"Memory {i+1}:\n{s} {p} {o}." for i, (s, p, o) in enumerate(claims))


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


split = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
print(f"{'source':10}{'claims':>8}{'trunk tokens':>15}{'evidence tokens':>18}{'saving':>9}")
tt = te = 0
for idx in (0, 2, 3, 4, 6, 7):
    sample = split[idx]
    meta = sample["metadata"] if isinstance(sample["metadata"], dict) else {}
    src = (meta.get("source") or "?").replace("factconsolidation_", "")
    claims, _ = parse(sample["context"])
    fwd = defaultdict(list)
    for _pos, s, p, o in claims: fwd[s].append((p, o))
    ents = set(fwd) | {o for v in fwd.values() for _p, o in v}
    a = b = c = n = 0
    for q, ans in zip(sample["questions"], sample["answers"]):
        hay = key(q)
        seeds = sorted([e for e in ents if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds: continue
        n += 1
        cl = hood(fwd, seeds[0], 3)
        a += len(cl)
        b += len(tok.encode(narrate(seeds[0], cl)))
        c += len(tok.encode(evidence(cl)))
    print(f"{src:10}{a/n:>8.1f}{b/n:>15.1f}{c/n:>18.1f}{1-b/max(c,1):>8.0%}")
    tt += b; te += c
print(f"\n  overall token saving from the trunk rendering: {1-tt/te:.0%}")
