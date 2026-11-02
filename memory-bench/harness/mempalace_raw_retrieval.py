#!/usr/bin/env python3
"""MemPalace's raw LongMemEval retrieval, re-implemented from its benchmark script for calibration.

Read at source: MemPalace/mempalace @ e8098348, benchmarks/longmemeval_bench.py,
build_palace_and_retrieve() (session granularity) and evaluate_retrieval(). The published 96.6 % R@5
is: for each question, one ChromaDB document per haystack session holding the session's USER turns
joined by newlines, ChromaDB's default embedding function (all-MiniLM-L6-v2, 384-d, ONNX), a cosine
nearest-neighbour query with the question text for the top 50, and recall_any@5 = whether any of the
question's answer_session_ids is among the top five session ids. The script is deterministic.

Why a re-implementation rather than their script: executing the external repository's code was
refused by the operator's tooling policy on 2026-11-02. This file is ours, uses the same library the
upstream script uses (`chromadb`, pinned to the range its pyproject allows), and writes the same
LongMemEval-format retrieval log, so its output is compared question for question with MemPalace's
committed `results_mempal_raw_session_20260414_1629.jsonl`. Agreement is the calibration.

    python3 mempalace_raw_retrieval.py <longmemeval_s_cleaned.json> --out <jsonl> [--limit N]
    python3 mempalace_raw_retrieval.py --compare <ours.jsonl> <theirs.jsonl>
"""

import argparse
import json
import statistics
import sys


def build_corpus(entry):
    corpus, ids, stamps = [], [], []
    for session, sid, date in zip(entry["haystack_sessions"], entry["haystack_session_ids"], entry["haystack_dates"]):
        user_turns = [t["content"] for t in session if t["role"] == "user"]
        if user_turns:
            corpus.append("\n".join(user_turns))
            ids.append(sid)
            stamps.append(date)
    return corpus, ids, stamps


def retrieve(client, entry, n_results=50):
    corpus, ids, stamps = build_corpus(entry)
    try:
        client.delete_collection("mempal_drawers")
    except Exception:  # noqa: BLE001 - absent on the first question
        pass
    collection = client.create_collection("mempal_drawers")
    collection.add(documents=corpus, ids=[f"doc_{i}" for i in range(len(corpus))],
                   metadatas=[{"corpus_id": c, "timestamp": s} for c, s in zip(ids, stamps)])
    results = collection.query(query_texts=[entry["question"]], n_results=min(n_results, len(corpus)),
                               include=["distances", "metadatas"])
    order = [int(rid.split("_")[1]) for rid in results["ids"][0]]
    seen = set(order)
    order += [i for i in range(len(corpus)) if i not in seen]
    return order, corpus, ids, stamps


def metrics(order, ids, correct, ks=(1, 3, 5, 10, 30, 50)):
    out = {}
    for k in ks:
        top = {ids[i] for i in order[:k]}
        out[f"recall_any@{k}"] = float(any(c in top for c in correct))
    return out


def run(data_path, out_path, limit):
    import chromadb
    data = json.load(open(data_path, encoding="utf-8"))
    if limit:
        data = data[:limit]
    client = chromadb.EphemeralClient()
    recalls = []
    with open(out_path, "w", encoding="utf-8") as f:
        for i, entry in enumerate(data):
            order, corpus, ids, stamps = retrieve(client, entry)
            m = metrics(order, ids, set(entry["answer_session_ids"]))
            recalls.append(m["recall_any@5"])
            row = {"question_id": entry["question_id"], "question_type": entry["question_type"], "question": entry["question"],
                   "answer": entry["answer"],
                   "retrieval_results": {"query": entry["question"],
                                         "ranked_items": [{"corpus_id": ids[j], "text": corpus[j], "timestamp": stamps[j]} for j in order],
                                         "metrics": {"session": m}}}
            f.write(json.dumps(row) + "\n")
            if (i + 1) % 25 == 0:
                print(f"  {i + 1}/{len(data)}  R@5 so far {statistics.mean(recalls):.4f}", flush=True)
    print(f"R@5: {statistics.mean(recalls):.4f} over {len(recalls)} questions -> {out_path}")


def compare(ours_path, theirs_path):
    load = lambda p: {json.loads(l)["question_id"]: json.loads(l) for l in open(p, encoding="utf-8") if l.strip()}
    ours, theirs = load(ours_path), load(theirs_path)
    common = [q for q in ours if q in theirs]
    def top5(r): return [it["corpus_id"] for it in r["retrieval_results"]["ranked_items"][:5]]
    same_set = sum(1 for q in common if set(top5(ours[q])) == set(top5(theirs[q])))
    same_order = sum(1 for q in common if top5(ours[q]) == top5(theirs[q]))
    r5 = lambda d: statistics.mean(d[q]["retrieval_results"]["metrics"]["session"]["recall_any@5"] for q in common)
    print(f"compared {len(common)} questions: identical top-5 sets {same_set}, identical top-5 order {same_order}")
    print(f"R@5 ours {r5(ours):.4f}  theirs {r5(theirs):.4f}  difference {100 * (r5(ours) - r5(theirs)):+.2f} points")
    diffs = [q for q in common if set(top5(ours[q])) != set(top5(theirs[q]))]
    for q in diffs[:10]:
        print(f"  {q}: ours {top5(ours[q])} theirs {top5(theirs[q])}")
    return 0 if len(diffs) <= 0.01 * len(common) else 1


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("data", nargs="?")
    ap.add_argument("--out")
    ap.add_argument("--limit", type=int, default=0)
    ap.add_argument("--compare", nargs=2, metavar=("OURS", "THEIRS"))
    args = ap.parse_args()
    if args.compare:
        return compare(*args.compare)
    if not args.data or not args.out:
        raise SystemExit(__doc__)
    run(args.data, args.out, args.limit)
    return 0


if __name__ == "__main__":
    sys.exit(main())
