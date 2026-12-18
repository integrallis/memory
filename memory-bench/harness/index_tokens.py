#!/usr/bin/env python3
"""#21: counts the rendered MEMORY.md files with hosted-reader tokenizers and writes the table.

Reads <dir>/MEMORY-<n>.md and <dir>/index-<n>.json (from IndexTokenCost, local tokenizer counts)
and the render-time summary of benchmark-results/2026-11-02-projection-render, and prints the
markdown table docs/projection-format.md carries. Never edit that table by hand.
"""
import hashlib
import json
import pathlib
import statistics
import sys

import tiktoken

d = pathlib.Path(sys.argv[1])
render = pathlib.Path(sys.argv[2])  # raw dir of the bench-box render runs
encodings = {"o200k_harmony": "gpt-oss", "cl100k_base": "cl100k"}
rows = []
for size in (100, 1000, 10000):
    text = (d / f"MEMORY-{size}.md").read_text(encoding="utf-8")
    local = json.loads((d / f"index-{size}.json").read_text())
    head = "\n".join(text.split("\n")[:200])
    counts = {name: len(tiktoken.get_encoding(enc).encode(text)) for enc, name in encodings.items()}
    head_counts = {name: len(tiktoken.get_encoding(enc).encode(head)) for enc, name in encodings.items()}
    colds = []
    for run in ("vps-cpx62-r1", "vps-cpx62-r2"):
        r = json.loads((render / run / f"render-{size}.json").read_text())
        if r.get("memoryMdSha256") != hashlib.sha256(text.encode("utf-8")).hexdigest():
            raise ValueError(
                "render timing is not bound to these index bytes; rerun ProjectionRenderSweep "
                "with index hashing (historical outputs without the digest cannot be joined)")
        colds.append(statistics.median(r["coldNanos"]) / 1e6)
    rows.append((size, local, counts, head_counts, colds))
    out = {"entries": size, "lines": local["lines"], "bytes": local["bytes"],
           "tokens": {"local": local["tokens"], **counts},
           "tokensFirst200Lines": {"local": local["tokensFirst200Lines"], **head_counts},
           "renderColdMsMedianPerReplicate": colds, "localTokenizer": local["tokenizer"]}
    (d / f"summary-{size}.json").write_text(json.dumps(out, indent=1) + "\n")

print("| entries | `MEMORY.md` lines | tokens, Qwen3 (local default family) | tokens, gpt-oss (o200k_harmony) | tokens, cl100k | tokens per entry (Qwen3) | cold render (bench box) |")
print("|---:|---:|---:|---:|---:|---:|---:|")
for size, local, counts, head_counts, colds in rows:
    print(f"| {size:,} | {local['lines']:,} | {local['tokens']:,} | {counts['gpt-oss']:,} | {counts['cl100k']:,} "
          f"| {local['tokens'] / size:.1f} | {min(colds):.0f}–{max(colds):.0f} ms |")
