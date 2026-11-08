"""#288 X1 step 1: oracle partition by source (O) versus one global store (G), plus diagnostic D.

Protocol: README.md in this directory, frozen before this script produced any data. BM25 only, no
embedder, no model, no network once the dataset is in the local Hugging Face cache.

Reuses memory-bench/harness/icl_granularity.py for the loader, the example parser, E51's chunker
and the BM25 index (k1=1.2, b=0.75, the Bm25TextIndex mirror). Scoring reads that index's postings,
lengths and average length directly and breaks score ties by document position (stream order), so
the result does not depend on Python's per-process string hashing.

    PYTHONHASHSEED=0 HF_DATASETS_OFFLINE=1 uv run --with datasets==5.1.0 python run_x1.py
"""

import argparse
import json
import math
import os
import platform
import random
import re
import subprocess
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", ".."))
sys.path.insert(0, os.path.join(ROOT, "memory-bench", "harness"))

from icl_granularity import B, K1, Bm25, chunk_examples, parse_examples, tokenize  # noqa: E402

SOURCES = [
    "icl_banking77_5900shot_balance",
    "icl_clinic150_7050shot_balance",
    "icl_nlu_8296shot_balance",
    "icl_trec_coarse_6600shot_balance",
    "icl_trec_fine_6400shot_balance",
]
SEEDS = [1, 2, 3]
SIZES = [16, 64, 256, 1000]
BUDGET = 1000
REVISION = "7ea066982b140a19337e17e60d45d4076e042faf"


def scores(index, query, allowed=None):
    """BM25 score of every matching document, as Bm25.search computes it, without the sort."""
    n = len(index.docs)
    out = defaultdict(float)
    for term in sorted(set(tokenize(query))):
        posting = index.postings.get(term)
        if not posting:
            continue
        idf = math.log(1.0 + (n - len(posting) + 0.5) / (len(posting) + 0.5))
        for i, freq in posting:
            if allowed is not None and i not in allowed:
                continue
            norm = index.lengths[i] / index.avg
            out[i] += idf * (freq * (K1 + 1.0)) / (freq + K1 * (1.0 - B + B * norm))
    return out


def top(score_map, k):
    """Highest scores first; ties broken by document position (lower position first)."""
    return sorted(score_map, key=lambda i: (-score_map[i], i))[:k]


def norm_text(t):
    return re.sub(r"\s+", " ", t.strip().lower())


def load():
    from datasets import load_dataset

    data = load_dataset("ai-hyz/MemoryAgentBench", split="Test_Time_Learning", revision=REVISION)
    by_source = {}
    for sample in data:
        meta = sample["metadata"]
        source = meta.get("source") if isinstance(meta, dict) else str(meta)
        if source in SOURCES:
            by_source[source] = sample
    missing = [s for s in SOURCES if s not in by_source]
    if missing:
        raise SystemExit(f"missing sources: {missing}")
    return by_source


def machine():
    def sh(cmd):
        try:
            return subprocess.run(cmd, capture_output=True, text=True, check=False).stdout.strip()
        except OSError as e:
            return f"unavailable: {e}"

    lines = [
        f"cpu: {sh(['sysctl', '-n', 'machdep.cpu.brand_string'])}",
        f"physical cores: {sh(['sysctl', '-n', 'hw.physicalcpu'])}",
        f"logical cpus: {sh(['sysctl', '-n', 'hw.logicalcpu'])}",
        f"memory bytes: {sh(['sysctl', '-n', 'hw.memsize'])}",
        f"cpu features (leaf7): {sh(['sysctl', '-n', 'machdep.cpu.leaf7_features'])}",
        f"os: {sh(['sw_vers', '-productName'])} {sh(['sw_vers', '-productVersion'])} "
        f"({sh(['uname', '-r'])})",
        f"python: {platform.python_version()}",
        f"git head: {sh(['git', '-C', ROOT, 'rev-parse', 'HEAD'])}",
        f"git dirty files: {len(sh(['git', '-C', ROOT, 'status', '--porcelain']).splitlines())}",
        "note: accuracy-only run on a shared laptop; no timing is recorded or claimed",
    ]
    try:
        import datasets

        lines.append(f"datasets: {datasets.__version__}")
    except ImportError:
        pass
    return "\n".join(lines) + "\n"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=os.path.join(HERE, "raw"))
    args = ap.parse_args()
    os.makedirs(args.out, exist_ok=True)

    raw = load()

    # Every labelled example, globally numbered, with its source. Questions per source.
    examples = []  # (source, text, label)
    unparsed = {}
    questions = {}
    for s in SOURCES:
        ex, skipped = parse_examples(raw[s]["context"])
        unparsed[s] = skipped
        examples.extend((s, t, l) for t, l in ex)
        golds = [str(a[0] if isinstance(a, list) else a) for a in raw[s]["answers"]]
        questions[s] = list(zip(list(raw[s]["questions"]), golds))
    src_examples = {s: [i for i, e in enumerate(examples) if e[0] == s] for s in SOURCES}

    # Descriptive: what the data can and cannot exercise.
    text_sources = defaultdict(set)
    for s, t, _ in examples:
        text_sources[norm_text(t)].add(s)
    overlap = {}
    for s in SOURCES:
        q_in_other = sum(1 for q, _ in questions[s] if text_sources.get(norm_text(q), set()) - {s})
        shared = len({norm_text(examples[i][1]) for i in src_examples[s]
                      if len(text_sources[norm_text(examples[i][1])]) > 1})
        q_in_own = sum(1 for q, _ in questions[s] if s in text_sources.get(norm_text(q), set()))
        overlap[s] = {
            "examples": len(src_examples[s]),
            "classes": len({examples[i][2] for i in src_examples[s]}),
            "questions": len(questions[s]),
            "unparsed_blocks": unparsed[s],
            "questions_verbatim_in_other_source": q_in_other,
            "questions_verbatim_in_own_source": q_in_own,
            "distinct_example_texts_shared_with_other_source": shared,
        }

    result = {
        "protocol": "benchmark-results/2026-11-08-x1-partition-vs-global/README.md",
        "dataset": {"name": "ai-hyz/MemoryAgentBench", "split": "Test_Time_Learning",
                    "revision": REVISION},
        "budget_tokens": BUDGET,
        "sizes": SIZES,
        "seeds": SEEDS,
        "sources": SOURCES,
        "data": overlap,
        "cells": {},
    }

    for seed in SEEDS:
        # The reader's per-example indexes. Stream order from Random(1000 + seed).
        ex_order = list(range(len(examples)))
        random.Random(1000 + seed).shuffle(ex_order)
        g_ex = Bm25([examples[i][1] for i in ex_order])  # position p holds example ex_order[p]
        o_ex = {}
        for s in SOURCES:
            ids = [i for i in ex_order if examples[i][0] == s]
            o_ex[s] = (ids, Bm25([examples[i][1] for i in ids]))
        # Per question: example id -> (score, position) under G's and O's reader index.
        g_read, o_read = {}, {}
        for s in SOURCES:
            ids, idx = o_ex[s]
            for qi, (q, _) in enumerate(questions[s]):
                g_read[(s, qi)] = {ex_order[p]: (v, p) for p, v in scores(g_ex, q).items()}
                o_read[(s, qi)] = {ids[p]: (v, p) for p, v in scores(idx, q).items()}

        def best_in(read, inside):
            cand = [i for i in inside if i in read]
            if not cand:
                return None
            return min(cand, key=lambda i: (-read[i][0], read[i][1]))

        for size in SIZES:
            k = max(1, BUDGET // size)
            records = []  # (source, [example ids]) chunked within each source, dataset order
            for s in SOURCES:
                ids = src_examples[s]
                local = [(examples[i][1], examples[i][2]) for i in ids]
                for c in chunk_examples(local, tokens_per_chunk=size,
                                        stride=max(1, int(size * 0.9))):
                    records.append((s, [ids[j] for j in c]))
            order = list(range(len(records)))
            random.Random(seed).shuffle(order)
            stream = [records[r] for r in order]

            def text(rec):
                return "\n\n".join(f"{examples[i][1]}\nlabel: {examples[i][2]}" for i in rec[1])

            g_rec = Bm25([text(r) for r in stream])
            o_rec = {}
            for s in SOURCES:
                part = [r for r in stream if r[0] == s]
                o_rec[s] = (part, Bm25([text(r) for r in part]))
            pos_by_source = {s: {p for p, r in enumerate(stream) if r[0] == s} for s in SOURCES}

            for s in SOURCES:
                cell = {"k": k, "records_total": len(stream), "records_source": len(o_rec[s][0]),
                        "G": [], "O": [], "D": [],
                        "G_no_retrieval": 0, "O_no_retrieval": 0, "D_no_retrieval": 0,
                        "G_records_retrieved": 0, "G_records_other_source": 0,
                        "G_picks": 0, "G_picks_other_source": 0}
                part, part_idx = o_rec[s]
                for qi, (q, gold) in enumerate(questions[s]):
                    arms = {
                        "G": ([stream[p] for p in top(scores(g_rec, q), k)], g_read[(s, qi)]),
                        "O": ([part[p] for p in top(scores(part_idx, q), k)], o_read[(s, qi)]),
                        "D": ([stream[p] for p in top(scores(g_rec, q, pos_by_source[s]), k)],
                              g_read[(s, qi)]),
                    }
                    for arm, (got, read) in arms.items():
                        if arm == "G":
                            cell["G_records_retrieved"] += len(got)
                            cell["G_records_other_source"] += sum(1 for r in got if r[0] != s)
                        inside = {i for r in got for i in r[1]}
                        pick = best_in(read, inside)
                        if pick is None:
                            cell[f"{arm}_no_retrieval"] += 1
                            cell[arm].append(0)
                            continue
                        ok = examples[pick][0] == s and examples[pick][2] == gold
                        cell[arm].append(1 if ok else 0)
                        if arm == "G":
                            cell["G_picks"] += 1
                            cell["G_picks_other_source"] += int(examples[pick][0] != s)
                result["cells"][f"{size}/{seed}/{s}"] = cell
                print(f"seed {seed} size {size:>4} k {k:>3} {s:<36} "
                      f"G {sum(cell['G'])/100:.2f} O {sum(cell['O'])/100:.2f} "
                      f"D {sum(cell['D'])/100:.2f}", flush=True)

    with open(os.path.join(args.out, "result.json"), "w") as f:
        json.dump(result, f, indent=1)
    with open(os.path.join(args.out, "machine.txt"), "w") as f:
        f.write(machine())


if __name__ == "__main__":
    main()
