#!/usr/bin/env python3
"""Merge DatasetSweep shard logs by query count, as the September ladder did.

    python3 merge-shards.py raw/*/shard-*.log

Reads each log's query count ("<dataset>[N@offset] — N queries ...") and its per-configuration
recall@k / MRR lines, and prints the query-weighted mean per configuration. Logs that carry the
runarm FAILED banner are refused.
"""
import re, sys
from collections import OrderedDict, defaultdict

tot_q = 0
acc = defaultdict(lambda: [0.0, 0.0])  # configuration -> [sum recall*n, sum mrr*n]
shards = []
for path in sys.argv[1:]:
    text = open(path, encoding="utf-8", errors="replace").read()
    if "ARM FAILED" in text:
        print(f"refusing {path}: carries the FAILED banner"); continue
    m = re.search(r"— (\d+) queries, (\d+) candidate documents", text)
    if not m:
        print(f"skipping {path}: no query line"); continue
    n = int(m.group(1)); tot_q += n
    lex = None
    for line in text.splitlines():
        r = re.match(r"\s+(semantic-only|lexical-only|hybrid|rrfK=\d+)\s+([0-9.]+)\s+([0-9.]+)\s", line)
        if r:
            acc[r.group(1)][0] += float(r.group(2)) * n
            acc[r.group(1)][1] += float(r.group(3)) * n
    shards.append((path.split("/")[-1], n))
print("shards:", shards, "total queries:", tot_q)
print(f"{'configuration':16s} {'recall@5':>9s} {'MRR':>7s}")
for cfg, (rs, ms) in acc.items():
    print(f"{cfg:16s} {rs / tot_q:9.3f} {ms / tot_q:7.3f}")
