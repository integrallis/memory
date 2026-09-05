"""Why is the answer unreachable? Three causes hide behind one number.

Ranking work is capped at ~55% of questions because the walk never reaches the gold answer. That
could be extraction missing the claim, entity keys not matching so the chain breaks at the join, or
the answer simply not being stated in the text. Those need completely different fixes, so they get
counted separately before anything is built.
"""

import json
import re
import sys
from collections import Counter

import networkx as nx
from datasets import load_dataset

data = json.load(open(sys.argv[1]))
HOPS = int(sys.argv[2]) if len(sys.argv) > 2 else 2
context = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))[
    data["sample"]
]["context"]
context_lower = context.lower()


def norm(v):
    return re.sub(r"\s+", "-", str(v).strip().lower())


graph = nx.DiGraph()
for t in data["triples"]:
    graph.add_edge(t["subject"], t["object_key"])
undirected = graph.to_undirected()
nodes = set(graph.nodes())
entities = list(nodes)


def seeds_for(question):
    hay = norm(question)
    found = [e for e in entities if len(e) > 2 and e in hay]
    found.sort(key=len, reverse=True)
    return found[:4]


def matches(node, gold):
    g = norm(gold)
    return node == g or (len(g) > 3 and g in node) or (len(node) > 3 and node in g)


buckets = Counter()
examples = {}

for question, answer in zip(data["questions"], data["answers"]):
    gold = answer[0] if isinstance(answer, list) else answer
    seeds = seeds_for(question)
    if not seeds:
        buckets["no seed entity matched the question"] += 1
        examples.setdefault("no seed entity matched the question", (question[:90], gold))
        continue

    reach = set()
    for seed in seeds:
        if seed in undirected:
            reach |= set(nx.single_source_shortest_path_length(undirected, seed, cutoff=HOPS))
    if any(matches(c, gold) for c in reach if c not in seeds):
        buckets["REACHED"] += 1
        continue

    in_graph = any(matches(n, gold) for n in nodes)
    in_text = norm(gold).replace("-", " ") in context_lower or gold.lower() in context_lower

    if in_graph:
        key = "answer IS a node but not connected to the seeds"
    elif in_text:
        key = "answer is in the text but was never extracted"
    else:
        key = "answer is not stated in the text at all"
    buckets[key] += 1
    examples.setdefault(key, (question[:90], gold))

total = sum(buckets.values())
print(f"\n=== sample {data['sample']}, {HOPS} hops, {len(data['triples'])} claims, "
      f"{graph.number_of_nodes()} entities ===")
for name, count in buckets.most_common():
    print(f"  {count:4} ({count / total:5.1%})  {name}")
    if name in examples:
        q, g = examples[name]
        print(f"          e.g. gold={g!r}  q={q!r}")

# Entity fragmentation: the analogue of the predicate problem, and the likeliest reason a chain
# breaks at the join rather than at either end.
print("\n=== entity keys that look like the same thing ===")
by_token = {}
for e in entities:
    for tok in e.split("-"):
        if len(tok) > 3:
            by_token.setdefault(tok, set()).add(e)
fragmented = {t: v for t, v in by_token.items() if len(v) > 1}
print(f"  {len(fragmented)} tokens appear in more than one entity key "
      f"(of {len(entities)} entities)")
for tok, group in sorted(fragmented.items(), key=lambda kv: -len(kv[1]))[:12]:
    print(f"    {tok}: {sorted(group)[:6]}{' ...' if len(group) > 6 else ''}")

# How much of the graph is a dead end: an object that is never a subject cannot be walked through,
# so every chain needing a second hop from it stops there.
objects_only = {n for n in nodes if graph.out_degree(n) == 0}
print(f"\n=== {len(objects_only)}/{len(nodes)} entities ({len(objects_only)/len(nodes):.1%}) "
      f"are objects only — nothing is asserted ABOUT them, so a chain cannot continue through them")
