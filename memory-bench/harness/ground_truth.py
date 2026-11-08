"""Ground truth for FactConsolidation, parsed exactly, with no model in the loop.

The context is a numbered list of templated Wikidata facts, and the number IS the ordering: a later
number restating a property is the correction. Parsing it with patterns rather than an LLM removes
extraction noise from the question entirely, so what remains is the task itself:

  F1  does the gold answer follow the LATEST statement?
  F2  with correct ordering, can a chain of current values reach the gold answer?

F2 is the ceiling for any retrieval that resolves contradictions correctly. If it is low, no amount
of retrieval work gets us there and we are measuring the wrong thing.
"""

import re
import sys
from collections import defaultdict

from datasets import load_dataset

# (regex, subject group, predicate, object group). Written from the measured template census, not
# from imagination; anything unmatched is counted and reported rather than silently dropped.
PATTERNS = [
    (r"^The author of (.+?) is (.+)$", 1, "author", 2),
    (r"^(.+?) is a citizen of (.+)$", 1, "citizen", 2),
    (r"^The capital of (.+?) is (.+)$", 1, "capital", 2),
    (r"^(.+?) is located in the continent of (.+)$", 1, "continent", 2),
    (r"^(.+?) is married to (.+)$", 1, "spouse", 2),
    (r"^(.+?) died in the city of (.+)$", 1, "death-city", 2),
    (r"^(.+?) was founded by (.+)$", 1, "founded-by", 2),
    (r"^(.+?) was founded in the city of (.+)$", 1, "founded-city", 2),
    (r"^(.+?) is associated with the sport of (.+)$", 1, "sport", 2),
    (r"^(.+?) was performed by (.+)$", 1, "performed-by", 2),
    (r"^(.+?) is affiliated with the religion of (.+)$", 1, "religion", 2),
    (r"^The chief executive officer of (.+?) is (.+)$", 1, "ceo", 2),
    (r"^(.+?) is famous for (.+)$", 1, "famous-for", 2),
    (r"^(.+?) was created in the country of (.+)$", 1, "created-country", 2),
    (r"^(.+?) was born in the city of (.+)$", 1, "birth-city", 2),
    (r"^The head of state of (.+?) is (.+)$", 1, "head-of-state", 2),
    (r"^The official language of (.+?) is (.+)$", 1, "official-language", 2),
    (r"^(.+?) is employed by (.+)$", 1, "employer", 2),
    (r"^The univer[si]{2}ty where (.+?) was educated is (.+)$", 1, "educated-at", 2),
    (r"^The head of government of (.+?) is (.+)$", 1, "head-of-government", 2),
    (r"^(.+?) worked in the city of (.+)$", 1, "work-city", 2),
    (r"^(.+?) plays the position of (.+)$", 1, "position", 2),
    (r"^The developer of (.+?) is (.+)$", 1, "developer", 2),
    (r"^(.+?) speaks the language of (.+)$", 1, "language", 2),
    (r"^The director of (.+?) is (.+)$", 1, "director", 2),
]


def key(v):
    return re.sub(r"\s+", " ", v.strip().rstrip(".")).strip().lower()


def statements(context):
    """Every numbered statement, in order, as (position, sentence) with its closing period."""
    return [(int(position), sentence.strip()) for position, sentence in
            re.findall(r"(\d+)\.\s+([^.]*?\.)", context)]


def parse(context):
    """Every numbered statement, in order, as (position, subject, predicate, object)."""
    claims, unmatched = [], 0
    for position, sentence in statements(context):
        text = sentence.rstrip(".")
        for pattern, si, predicate, oi in PATTERNS:
            m = re.match(pattern, text)
            if m:
                claims.append((int(position), key(m.group(si)), predicate, key(m.group(oi))))
                break
        else:
            unmatched += 1
    return claims, unmatched


def current_view(claims):
    """The latest statement wins, per (subject, predicate) — what supersession should produce."""
    latest = {}
    for position, s, p, o in claims:
        if (s, p) not in latest or position > latest[(s, p)][0]:
            latest[(s, p)] = (position, o)
    view = defaultdict(dict)
    for (s, p), (_, o) in latest.items():
        view[s][p] = o
    return view


def all_values(claims):
    """Every value ever asserted, ignoring ordering — the no-supersession comparison."""
    view = defaultdict(lambda: defaultdict(set))
    for _, s, p, o in claims:
        view[s][p].add(o)
    return view


def reach(view, seed, hops, current=True):
    """Everything reachable in `hops`, following current values only or all values."""
    frontier, seen = {seed}, {seed}
    for _ in range(hops):
        nxt = set()
        for node in frontier:
            for _p, val in (view.get(node, {}) or {}).items():
                nxt |= {val} if current else set(val)
        nxt -= seen
        seen |= nxt
        frontier = nxt
    return seen - {seed}


def main():
    sample_idx = int(sys.argv[1]) if len(sys.argv) > 1 else 0
    sample = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))[sample_idx]
    claims, unmatched = parse(sample["context"])
    cur, everything = current_view(claims), all_values(claims)

    print(f"sample {sample_idx}: {len(claims)} claims parsed exactly, {unmatched} sentences unmatched")
    contested = sum(1 for s in everything for p in everything[s] if len(everything[s][p]) > 1)
    print(f"  properties restated with a different value (i.e. corrected): {contested}")

    entities = set(cur) | {v for s in cur for v in cur[s].values()}
    stats = {"no_seed": 0, "cur": [0, 0, 0, 0], "all": [0, 0, 0, 0]}
    for question, answer in zip(sample["questions"], sample["answers"]):
        gold = key(answer[0] if isinstance(answer, list) else answer)
        hay = key(question)
        seeds = sorted([e for e in entities if len(e) > 3 and e in hay], key=len, reverse=True)
        if not seeds:
            stats["no_seed"] += 1
            continue
        seed = seeds[0]
        for hops in (1, 2, 3, 4):
            if any(gold == n or (len(gold) > 3 and gold in n) for n in reach(cur, seed, hops)):
                stats["cur"][hops - 1] += 1
            if any(gold == n or (len(gold) > 3 and gold in n)
                   for n in reach(everything, seed, hops, current=False)):
                stats["all"][hops - 1] += 1

    n = len(sample["questions"])
    print(f"  questions: {n}, no seed matched: {stats['no_seed']}\n")
    print("  gold reachable from the question's entity, by hop budget:")
    print(f"    {'hops':6}{'CURRENT values only':>24}{'ALL values ever asserted':>28}")
    for h in range(4):
        print(f"    {h+1:<6}{stats['cur'][h]:>10} = {stats['cur'][h]/n:5.2f}"
              f"{stats['all'][h]:>18} = {stats['all'][h]/n:5.2f}")


if __name__ == "__main__":
    main()
