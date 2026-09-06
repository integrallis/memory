"""Deductive predicate-chain matching, against the associative walk it would replace.

The walk answers "what is near this entity" and hands back a neighbourhood: measured SubEM 0.187
with F1 0.024, which is the signature of finding the answer and drowning it. A chain answers "bind
?z in (?x spouse ?y) and (?y death-place ?z)" and hands back a value.

The questions are compositional by construction — "the country of citizenship of the spouse of the
author of X" — and they are written in the same relation vocabulary the extractor produces, because
both descend from Wikidata. So the chain is recoverable from the question by matching our own
canonical predicates against it, in reading order, reversed.

Measures both arms on the same graphs and the same questions. No server, no model, no benchmark run.
"""

import json
import re
import sys
from collections import defaultdict

HOPS = 3
RELAXED = __import__('os').environ.get('RELAXED') == '1'


def norm(v):
    return re.sub(r"\s+", "-", str(v).strip().lower())


def load(path):
    d = json.load(open(path))
    forward = defaultdict(list)   # subject -> [(predicate, object_key, object)]
    inverse = defaultdict(list)   # object_key -> [(predicate, subject, subject)]
    entities, predicates = set(), set()
    for t in d["triples"]:
        forward[t["subject"]].append((t["predicate"], t["object_key"], t["object"]))
        inverse[t["object_key"]].append((t["predicate"], t["subject"], t["subject"]))
        entities.add(t["subject"])
        entities.add(t["object_key"])
        predicates.add(t["predicate"])
    return d, forward, inverse, entities, predicates


def seeds_in(question, entities, limit=3):
    hay = norm(question)
    found = [e for e in entities if len(e) > 3 and e in hay]
    found.sort(key=len, reverse=True)
    return found[:limit]


# Connectives that survive in the claim base as leftovers but are never a step in a question's
# chain. Matching them turns "the religion associated with X" into a two-hop chain when it is one.
CONNECTIVES = {"associated", "associated-with", "affiliated", "affiliated-with", "related",
               "related-to", "is", "has", "connected", "linked", "involved", "part-of"}


def stem(p):
    """Crude relation identity: enough to make founded ~ founded-by and continent ~ continent-of.

    This is a stand-in for the predicate vocabulary, which exists as an SPI and is empty. If chains
    execute under it, relation normalisation is the missing piece and the SPI is where it belongs.
    """
    for tail in ("-by", "-of", "-in", "-at", "-to", "-with", "-from", "-for"):
        if p.endswith(tail) and len(p) > len(tail) + 2:
            p = p[: -len(tail)]
    return p.rstrip("s")


def chain_of(question, predicates, seed):
    """The predicates the question names, in reading order, reversed.

    'the A of the B of the C of X' applies C first, so the chain runs from the seed outwards in the
    reverse of the order the words appear. Longest match wins at each position so that
    'country-of-citizenship' is not read as 'country'.
    """
    hay = norm(question)
    # Do not let the seed's own text supply predicates.
    hay = hay.replace(seed, " ")
    hits = []
    for p in predicates:
        if len(p) < 5 or p in CONNECTIVES:
            continue
        start = hay.find(p)
        if start >= 0:
            hits.append((start, p))
    hits.sort()
    # Drop a match wholly contained in an earlier, longer one at the same place.
    kept = []
    for pos, p in hits:
        if any(pos >= q and pos + len(p) <= q + len(o) and p != o for q, o in hits):
            continue
        kept.append((pos, p))
    return [p for _, p in reversed(kept)]


def follow(current, predicate, forward, inverse, relaxed=False):
    """One hop. Both directions, because extraction fixes a canonical direction and a question
    may name the relation from either end. `relaxed` compares relation stems instead of exact
    strings — the job a supplied vocabulary would do properly."""
    want = stem(predicate) if relaxed else predicate
    nxt = set()
    for node in current:
        for p, key, _ in forward.get(node, []):
            if (stem(p) if relaxed else p) == want:
                nxt.add(key)
        for p, key, _ in inverse.get(node, []):
            if (stem(p) if relaxed else p) == want:
                nxt.add(key)
    return nxt


def neighbourhood(seed, forward, inverse, hops):
    seen, frontier = {seed}, {seed}
    for _ in range(hops):
        nxt = set()
        for node in frontier:
            nxt |= {k for _, k, _ in forward.get(node, [])}
            nxt |= {k for _, k, _ in inverse.get(node, [])}
        nxt -= seen
        seen |= nxt
        frontier = nxt
    return seen - {seed}


def hits_gold(node, gold):
    g = norm(gold)
    return node == g or (len(g) > 3 and g in node) or (len(node) > 3 and node in g)


for path in sys.argv[1:]:
    d, forward, inverse, entities, predicates = load(path)
    stats = {
        "questions": 0, "no_seed": 0, "no_chain": 0,
        "chain_answered": 0, "chain_correct": 0, "chain_sizes": [],
        "walk_reachable": 0, "walk_sizes": [],
    }
    for question, answer in zip(d["questions"], d["answers"]):
        gold = answer[0] if isinstance(answer, list) else answer
        stats["questions"] += 1
        found = seeds_in(question, entities)
        if not found:
            stats["no_seed"] += 1
            continue
        seed = found[0]

        # --- associative walk, the arm we have ---
        near = neighbourhood(seed, forward, inverse, HOPS)
        stats["walk_sizes"].append(len(near))
        if any(hits_gold(n, gold) for n in near):
            stats["walk_reachable"] += 1

        # --- deductive chain, the arm under test ---
        chain = chain_of(question, predicates, seed)
        if not chain:
            stats["no_chain"] += 1
            continue
        current = {seed}
        for predicate in chain[:HOPS]:
            current = follow(current, predicate, forward, inverse, relaxed=RELAXED)
            if not current:
                break
        if current:
            stats["chain_answered"] += 1
            stats["chain_sizes"].append(len(current))
            if any(hits_gold(n, gold) for n in current):
                stats["chain_correct"] += 1

    n = stats["questions"]
    avg = lambda xs: sum(xs) / len(xs) if xs else 0
    print(f"\n=== {path.split('/')[-1]}  ({len(d['triples'])} claims, {n} questions) ===")
    print(f"  no seed entity matched      : {stats['no_seed']}")
    print(f"  no predicate chain parsed   : {stats['no_chain']}")
    print(f"  chain produced a binding    : {stats['chain_answered']}")
    print()
    print(f"  WALK  gold reachable in {HOPS} hops : {stats['walk_reachable']:3}/{n}"
          f"  = {stats['walk_reachable']/n:.3f}   candidates returned: {avg(stats['walk_sizes']):.0f}")
    print(f"  CHAIN gold among the bindings     : {stats['chain_correct']:3}/{n}"
          f"  = {stats['chain_correct']/n:.3f}   bindings returned:   {avg(stats['chain_sizes']):.1f}")
    if stats["chain_answered"]:
        print(f"  CHAIN precision when it answers   : "
              f"{stats['chain_correct']/stats['chain_answered']:.3f}")
