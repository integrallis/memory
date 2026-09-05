"""Which ranking picks the answer out of a walked neighbourhood?

Framing matters here and my first one was wrong. Centrality does not help *seeding*: the question
names its own entities, and a global score is by definition the same for every question. Where it
could earn its place is *ranking what a walk reaches* — a two-hop neighbourhood is large, we dump
all of it into context, and that is exactly why SubEM says the answer is present while F1 says it
arrives buried.

So: seed from the entities the question names, walk two hops, and ask which ordering puts the gold
answer near the top. Cheap baselines included on purpose — if hop distance alone wins, no centrality
is worth its cost.
"""

import json
import re
import sys

import networkx as nx

data = json.load(open(sys.argv[1] if len(sys.argv) > 1 else "/tmp/lru2/claimgraph_0.json"))
HOPS = int(sys.argv[2]) if len(sys.argv) > 2 else 2
TOPS = (1, 3, 5, 10, 20)


def norm(v):
    return re.sub(r"\s+", "-", str(v).strip().lower())


graph = nx.MultiDiGraph()
for t in data["triples"]:
    graph.add_edge(t["subject"], t["object_key"], predicate=t["predicate"])
print(f"graph: {graph.number_of_nodes()} entities, {graph.number_of_edges()} claims")

simple = nx.DiGraph(graph)
undirected = simple.to_undirected()

# Question-independent scores, computed once. That they are computed once is the point: a global
# score cannot answer a question it has never seen.
glob = {
    "degree": dict(simple.degree()),
    "pagerank": nx.pagerank(simple),
    "betweenness": nx.betweenness_centrality(simple),
    "katz": nx.katz_centrality_numpy(simple),
}
hubs, authorities = nx.hits(simple, max_iter=500, normalized=True)
glob["hits_hub"] = hubs
glob["hits_authority"] = authorities

entities = list(graph.nodes())


def seeds_for(question):
    """Our current seeding: entities the question names, longest match first."""
    hay = norm(question)
    found = [e for e in entities if len(e) > 2 and e in hay]
    found.sort(key=len, reverse=True)
    return found[:4]


def neighbourhood(seeds):
    """Entities within HOPS, with the distance of the closest seed."""
    reach = {}
    for seed in seeds:
        if seed not in undirected:
            continue
        for node, dist in nx.single_source_shortest_path_length(
                undirected, seed, cutoff=HOPS).items():
            if node not in reach or dist < reach[node]:
                reach[node] = dist
    return reach


def hits_gold(node, gold):
    g = norm(gold)
    return node == g or (len(g) > 3 and g in node) or (len(node) > 3 and node in g)


results = {name: {k: 0 for k in TOPS} for name in
           ["arbitrary", "distance", "ppr", "ppr20_then_katz", "ppr_x_katz",
            "ppr_x_authority", *glob]}
evaluated = 0
no_seed = 0
unreachable = 0

for question, answer in zip(data["questions"], data["answers"]):
    gold = answer[0] if isinstance(answer, list) else answer
    seeds = seeds_for(question)
    if not seeds:
        no_seed += 1
        continue
    reach = neighbourhood(seeds)
    candidates = [n for n in reach if n not in seeds]
    if not candidates:
        continue
    if not any(hits_gold(c, gold) for c in candidates):
        unreachable += 1
        continue  # no ranking can find what the walk never reached
    evaluated += 1

    # Personalised PageRank: restarts at the question's own entities, so it is the only scorer
    # here that has seen the question at all.
    personalisation = {n: (1.0 if n in seeds else 0.0) for n in simple.nodes()}
    ppr = nx.pagerank(simple, personalization=personalisation, alpha=0.85)

    orderings = {
        "arbitrary": candidates,  # insertion order: the do-nothing control
        "distance": sorted(candidates, key=lambda c: reach[c]),
        "ppr": sorted(candidates, key=lambda c: -ppr.get(c, 0.0)),
    }
    for name, scores in glob.items():
        orderings[name] = sorted(candidates, key=lambda c: -scores.get(c, 0.0))

    # The two profiles are complementary rather than competing: PPR knows which candidates are
    # near *this* question, global authority knows which are the kind of thing an answer is. Test
    # composing them instead of choosing.
    kz = glob["katz"]
    au = glob["hits_authority"]
    orderings["ppr20_then_katz"] = sorted(
        sorted(candidates, key=lambda c: -ppr.get(c, 0.0))[:20], key=lambda c: -kz.get(c, 0.0)
    ) + sorted(candidates, key=lambda c: -ppr.get(c, 0.0))[20:]
    orderings["ppr_x_katz"] = sorted(
        candidates, key=lambda c: -(ppr.get(c, 0.0) * kz.get(c, 0.0))
    )
    orderings["ppr_x_authority"] = sorted(
        candidates, key=lambda c: -(ppr.get(c, 0.0) * au.get(c, 0.0))
    )

    for name, order in orderings.items():
        rank = next((i for i, c in enumerate(order) if hits_gold(c, gold)), None)
        if rank is not None:
            for k in TOPS:
                if rank < k:
                    results[name][k] += 1

print(f"\nquestions: {len(data['questions'])}, "
      f"no seed matched: {no_seed}, gold unreachable in {HOPS} hops: {unreachable}, "
      f"scored: {evaluated}")
if not evaluated:
    sys.exit("nothing to score")

print(f"\nanswer found within top-k of the walked neighbourhood (n={evaluated})")
print(f"{'method':16} " + " ".join(f"@{k:<5}" for k in TOPS))
for name in sorted(results, key=lambda n: -results[n][TOPS[1]]):
    row = " ".join(f"{results[name][k] / evaluated:.3f}" for k in TOPS)
    print(f"{name:16} {row}")
