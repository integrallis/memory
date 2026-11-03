#!/usr/bin/env python3
"""Dumps the Conflict_Resolution contexts as the harness chunks them, for the #134 S1 probe.

Uses run_memory_bench.py's own chunk_text (1000 tokens, 100 overlap, tiktoken gpt-4o-mini) and its
pinned DATASET_REVISION, so the probe extracts from exactly the chunks the end-to-end cell ingests.
The single-hop and multi-hop samples share their contexts, so each distinct context is dumped once.

Usage: dump_cr_chunks.py <out.json> [context-token-labels ...]   (default: 32k 64k)
"""
import hashlib
import json
import sys

import run_memory_bench as rmb
from datasets import load_dataset

out = sys.argv[1]
wanted = set(sys.argv[2:] or ["32k", "64k"])
samples = load_dataset(rmb.DATASET, split="Conflict_Resolution", revision=rmb.DATASET_REVISION)
seen = {}
for sample in samples:
    source = sample["metadata"]["source"]  # e.g. factconsolidation_mh_32k
    label = source.rsplit("_", 1)[-1]
    if label not in wanted or label in seen:
        continue
    seen[label] = {
        "source": source,
        "contextSha256": hashlib.sha256(sample["context"].encode("utf-8")).hexdigest(),
        "chunks": rmb.chunk_text(sample["context"], rmb.CHUNK_SIZE, rmb.CHUNK_OVERLAP),
    }
document = {
    "dataset": rmb.DATASET,
    "revision": rmb.DATASET_REVISION,
    "chunkSize": rmb.CHUNK_SIZE,
    "chunkOverlap": rmb.CHUNK_OVERLAP,
    "contexts": [seen[k] for k in sorted(seen, key=lambda k: int(k.rstrip("k")))],
}
with open(out, "w", encoding="utf-8") as f:
    json.dump(document, f, ensure_ascii=False, indent=1)
print(out, {c["source"]: len(c["chunks"]) for c in document["contexts"]})
