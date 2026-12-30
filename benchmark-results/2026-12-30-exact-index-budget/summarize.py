#!/usr/bin/env python3
"""Regenerate reader-budget decisions from retained independent measurements."""
import hashlib
import json
from pathlib import Path
import re

from capture import ARMS, MODEL_SHA

HERE = Path(__file__).resolve().parent
CONTROL_SHA = "0e6fe0c71bed59171ea36e6af9eaa8dd6ff36d489b186afc8f5ccf96eba4aed2"
TOKENIZER = "modeljars:org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1"


def summarize(rows):
    if len(rows) != len(ARMS) or {r["arm"] for r in rows} != set(ARMS):
        raise ValueError("missing, repeated or unknown arms")
    corpus = {r["corpusSha256"] for r in rows}
    record_files = {r["recordFilesSha256"] for r in rows}
    if len(corpus) != 1 or len(record_files) != 1:
        raise ValueError("different corpora across arms")
    decisions = []
    for arm, (context, budget, cap) in ARMS.items():
        r = next(r for r in rows if r["arm"] == arm)
        if r.get("tokenBudgetEnforced") is not bool(cap):
            raise ValueError("exact token enforcement differs from protocol")
        for key in ("entries", "readerContextTokens", "indexBudgetTokens", "maxEntries",
                    "tokens", "oracleTokens", "lines", "bytes", "listedRecords", "pagedRecords",
                    "pageCount", "maxHeapBytes"):
            if type(r[key]) is not int or r[key] < 0:
                raise ValueError("invalid numeric field: " + key)
        for key in ("corpusSha256", "recordFilesSha256", "coverageSha256", "indexSha256", "oracleIdsSha256"):
            if not re.fullmatch(r"[a-f0-9]{64}", r[key]):
                raise ValueError("invalid digest: " + key)
        if (r["readerContextTokens"], r["indexBudgetTokens"], r["maxEntries"]) != (context, budget, cap):
            raise ValueError("changed predeclared budget or cap")
        if r["artifactSha256"] != MODEL_SHA or r["tokenizer"] != TOKENIZER or r["maxHeapBytes"] != 4 * 1024**3:
            raise ValueError("wrong model, tokenizer or heap")
        if r["tokens"] <= 0 or r["tokens"] != r["oracleTokens"]:
            raise ValueError("missing tokens or oracle disagreement")
        if r["entries"] != 10000 or r["listedRecords"] + r["pagedRecords"] != 10000:
            raise ValueError("incomplete corpus coverage")
        if r["coverageSha256"] != r["recordFilesSha256"]:
            raise ValueError("different coverage and corpus")
        if cap:
            if r["selector"] != "MOST_RECENT" or not 0 < r["listedRecords"] <= cap:
                raise ValueError("wrong selector or invalid entry bound")
            if r["pageCount"] != (r["pagedRecords"] + cap - 1) // cap:
                raise ValueError("invalid overflow page count")
            fits = r["tokens"] <= budget and r["lines"] <= 200 and r["bytes"] <= 25000
        else:
            if (r["selector"], r["tokens"], r["indexSha256"], r["listedRecords"], r["pageCount"]) != (
                    "BY_ID", 659871, CONTROL_SHA, 10000, 0):
                raise ValueError("unlimited control does not reproduce #21")
            fits = None
        decisions.append({key: r[key] for key in (
            "arm", "readerContextTokens", "indexBudgetTokens", "maxEntries", "listedRecords",
            "pagedRecords", "pageCount", "lines", "bytes", "tokens")} | {
                "fitsDeclaredBudgetAndCeilings": fits})
    return {"scope": "Exact configured tokenizer budget; no retrieval-quality or other-tokenizer claim",
            "corpusSha256": next(iter(corpus)), "arms": decisions}


def main():
    raw = (HERE / "raw/results.json").read_bytes()
    environment = json.loads((HERE / "environment.json").read_text())
    if hashlib.sha256(raw).hexdigest() != environment["resultSha256"]:
        raise ValueError("retained raw result changed")
    result = summarize(json.loads(raw))
    (HERE / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    table = ["| Arm | Entry cap | Listed / paged | Pages | Lines | UTF-8 bytes | Tokens / budget | Fits |",
             "| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |"]
    for r in result["arms"]:
        budget = f"{r['indexBudgetTokens']:,}" if r["maxEntries"] else "unlimited"
        fits = "control" if r["fitsDeclaredBudgetAndCeilings"] is None else (
            "yes" if r["fitsDeclaredBudgetAndCeilings"] else "NO")
        table.append(f"| {r['arm']} | {r['maxEntries']} | {r['listedRecords']:,} / "
                     f"{r['pagedRecords']:,} | {r['pageCount']} | {r['lines']:,} | {r['bytes']:,} | "
                     f"{r['tokens']:,} / {budget} | {fits} |")
    (HERE / "table.md").write_text("\n".join(table) + "\n")


if __name__ == "__main__":
    main()
