#!/usr/bin/env python3
"""Independently check navigation and tokenize the exact private index bytes.

Usage: capture.py PRIVATE_OUTPUT MODEL_GGUF RESULT_JSON
Retains counts and hashes, not conversation excerpts or token arrays.
"""
import ast
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import sys

MODEL_SHA = "da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4"
ORACLE_SHA = "d2dc0cea7f2fa6cad05d0fd3a20bf7317bc7486112d25d763cd905545c2e54a3"
ARMS = {"unlimited": (0, 0, 0), "context-40000": (40000, 4000, 60),
        "context-128000": (128000, 12800, 192)}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def links(text):
    return re.findall(r"^(?:- )?\[.*?\]\(([^)]+)\)(?: [—-] .*)?$", text, re.MULTILINE)


def coverage(directory, expected, cap):
    pages = sorted(directory.glob("MORE-*.md"), key=lambda p: int(p.stem[5:]))
    if [p.name for p in pages] != [f"MORE-{i}.md" for i in range(len(pages))]:
        raise ValueError("non-contiguous overflow pages")
    root = (directory / "index.md").read_text()
    allowed = set(expected) | {"MEMORY.md", "history/CLOSED.md"} | {p.name for p in pages}
    all_records = []
    head_count = 0
    for i, page in enumerate([directory / "MEMORY.md"] + pages):
        targets = links(page.read_text())
        if set(targets) - allowed:
            raise ValueError("dangling navigation link")
        records = [target for target in targets if target in expected]
        if i == 0:
            head_count = len(records)
            if pages and "MORE-0.md" not in targets:
                raise ValueError("overflow unreachable from index")
        else:
            if not records or len(records) > cap:
                raise ValueError("invalid overflow page size")
            page_number = i - 1
            parent_line = f"- [MORE-{page_number}](MORE-{page_number}.md) - More memories (page {page_number})."
            if parent_line not in root.splitlines():
                raise ValueError("overflow page missing matching parent listing")
            neighbours = ({f"MORE-{page_number - 1}.md"} if page_number else set())
            if i < len(pages):
                neighbours.add(f"MORE-{page_number + 1}.md")
            if not neighbours <= set(targets):
                raise ValueError("broken page chain")
        all_records.extend(records)
    if len(all_records) != len(expected) or set(all_records) != expected:
        raise ValueError("index and pages do not cover the exact corpus once")
    if cap and head_count > cap:
        raise ValueError("entry cap exceeded")
    if not cap and pages:
        raise ValueError("unlimited control unexpectedly paged")
    return {"listedRecords": head_count, "pagedRecords": len(expected) - head_count,
            "pageCount": len(pages), "coverageSha256": digest(
                ("\n".join(sorted(all_records)) + "\n").encode())}


def main():
    source, model, destination = map(Path, sys.argv[1:])
    if destination.exists():
        raise ValueError("refusing to overwrite a prior result")
    oracle = Path(shutil.which("llama-tokenize"))
    if digest(model.read_bytes()) != MODEL_SHA or digest(oracle.read_bytes()) != ORACLE_SHA:
        raise ValueError("wrong model or oracle binary")
    record_bytes = (source / "records.txt").read_bytes()
    expected = set(record_bytes.decode().splitlines())
    if len(expected) != 10000 or len(record_bytes.decode().splitlines()) != 10000:
        raise ValueError("invalid corpus manifest")
    results = []
    for arm, (context, budget, cap) in ARMS.items():
        directory = source / arm
        result = json.loads((directory / "result.json").read_text())
        if result.get("tokenBudgetEnforced") is not bool(cap):
            raise ValueError("exact token enforcement differs from protocol")
        raw = (directory / "MEMORY.md").read_bytes()
        if (result["arm"], result["readerContextTokens"], result["indexBudgetTokens"],
                result["maxEntries"]) != (arm, context, budget, cap):
            raise ValueError("instrument arm differs from protocol")
        if result["artifactSha256"] != MODEL_SHA or result["maxHeapBytes"] != 4 * 1024**3:
            raise ValueError("wrong model or heap")
        if result["recordFilesSha256"] != digest(record_bytes) or result["indexSha256"] != digest(raw):
            raise ValueError("instrument hashes differ from actual bytes")
        if result["bytes"] != len(raw) or result["lines"] != raw.count(b"\n"):
            raise ValueError("instrument bounds differ from actual bytes")
        result.update(coverage(directory, expected, cap))
        output = subprocess.run([str(oracle), "-m", str(model), "-f", str(directory / "MEMORY.md"),
                                 "--ids", "--no-bos", "--no-escape", "--log-disable"],
                                check=True, capture_output=True, timeout=120).stdout
        ids = ast.literal_eval(output.decode())
        if not isinstance(ids, list) or not all(type(n) is int and n >= 0 for n in ids):
            raise ValueError("invalid oracle output")
        result.update(oracleTokens=len(ids), oracleIdsSha256=digest(output))
        results.append(result)
        print(f"{arm}: Java/oracle {result['tokens']}/{len(ids)}; budget {budget}; "
              f"listed {result['listedRecords']}; paged {result['pagedRecords']}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(results, indent=2) + "\n")
    if any(r["tokens"] != r["oracleTokens"] for r in results):
        raise ValueError("oracle disagreement; rejected results retained")


if __name__ == "__main__":
    main()
