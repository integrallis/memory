"""Independently validate retained rankings and derive evidence-turn retrieval metrics."""
import argparse
import collections
import gzip
import hashlib
import json
from pathlib import Path
from prepare import PINS

ARMS = ("keyword", "hybrid-0.0", "hybrid-0.5")
MODES = ("ANY", "ALL")
KS = (1, 5, 10)


def read_rankings(root):
    path = root / "rankings.jsonl"
    if path.exists():
        return [json.loads(line) for line in path.read_text().splitlines()]
    with gzip.open(root / "rankings.jsonl.gz", "rt") as stream:
        return [json.loads(line) for line in stream]


def summarize(root):
    root = Path(root)
    receipt = json.loads((root / "receipt.json").read_text())
    manifest_path = root / "manifest.json"
    if manifest_path.exists():
        manifest = json.loads(manifest_path.read_text())
    else:
        with gzip.open(root / "manifest.json.gz", "rt") as stream:
            manifest = json.load(stream)
    if receipt.get("status") != "complete":
        raise ValueError("incomplete run")
    if receipt["kind"] == "published":
        spec = json.loads(Path(__file__).with_name("fixture-spec.json").read_text())
        actual = hashlib.sha256(json.dumps(manifest, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        if manifest["pins"] != PINS or actual != spec["manifestSha256"] or receipt["inputSha256"] != spec["inputSha256"]:
            raise ValueError("frozen input or manifest changed")
        if receipt.get("modelSha256") != "2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6":
            raise ValueError("model pin changed")
        if receipt.get("instrumentSha256") != hashlib.sha256(Path(__file__).with_name("SearchQualification.java").read_bytes()).hexdigest():
            raise ValueError("instrument source changed")
    if receipt["kind"] not in ("preflight", "published"):
        raise ValueError("unknown run kind")
    queries, known, corpora = {}, {}, set()
    for corpus in manifest["corpora"]:
        cid = corpus["id"]
        if cid in corpora:
            raise ValueError("duplicate corpus")
        corpora.add(cid)
        ids = [e["id"] for e in corpus["events"]]
        if len(set(ids)) != len(ids):
            raise ValueError("duplicate event")
        known[cid] = set(ids)
        for q in corpus["queries"]:
            key = (corpus["dataset"], cid, q["id"])
            if key in queries or not q["gold"] or not set(q["gold"]) <= known[cid]:
                raise ValueError("invalid query or gold IDs")
            queries[key] = q
    results = {}
    for row in read_rankings(root):
        key = (row["dataset"], row["corpus"], row["query"])
        arm = (row["mode"], row["arm"])
        full = (*key, *arm)
        if key not in queries or arm[0] not in MODES or arm[1] not in ARMS or full in results:
            raise ValueError("unknown or duplicate ranking")
        hits = row["hits"]
        if len(hits) > 10 or len(set(hits)) != len(hits) or not set(hits) <= known[key[1]]:
            raise ValueError("unknown, duplicate or excess hit")
        results[full] = hits
    expected = {(*q, mode, arm) for q in queries for mode in MODES for arm in ARMS}
    if set(results) != expected:
        raise ValueError("missing rankings")
    groups = collections.defaultdict(list)
    for key, q in queries.items():
        gold = set(q["gold"])
        for mode in MODES:
            keyword = results[(*key, mode, "keyword")]
            for arm in ARMS:
                hits = results[(*key, mode, arm)]
                if hits[:len(keyword)] != keyword:
                    raise ValueError("keyword prefix changed")
                observation = {"empty": int(not hits), "keywordFilled": int(len(keyword) == 10),
                               "mrr10": next((1 / (i + 1) for i, hit in enumerate(hits) if hit in gold), 0)}
                for k in KS:
                    found = gold.intersection(hits[:k])
                    observation[f"recall{k}"] = len(found) / len(gold)
                    observation[f"hit{k}"] = int(bool(found))
                groups[(key[0], mode, arm)].append(observation)
    cells = []
    for (dataset, mode, arm), rows in sorted(groups.items()):
        cell = {"dataset": dataset, "mode": mode, "arm": arm, "questions": len(rows)}
        for metric in rows[0]:
            total = sum(r[metric] for r in rows)
            cell[metric] = total if metric in ("empty", "keywordFilled") else round(total / len(rows), 9)
        cells.append(cell)
    datasets = sorted({c["dataset"] for c in cells})
    outcomes = []
    for mode in MODES:
        for arm in ARMS[1:]:
            deltas = {}
            for dataset in datasets:
                selected = {(c["mode"], c["arm"]): c for c in cells if c["dataset"] == dataset}
                deltas[dataset] = round(selected[(mode, arm)]["recall10"] - selected[(mode, "keyword")]["recall10"], 9)
            outcomes.append({"mode": mode, "arm": arm, "recall10Deltas": deltas,
                             "positiveOnEveryDataset": all(v > 0 for v in deltas.values())})
    return {"kind": receipt["kind"], "rankings": len(results), "queries": len(queries),
            "corpora": len(corpora), "exclusions": dict(sorted(collections.Counter(e["reason"] for e in manifest["excluded"]).items())),
            "cells": cells, "outcomes": outcomes}


def table(summary):
    lines = ["# Conversation-search retrieval results", "",
             "Generated from retained per-query rankings. Recall measures the fraction of annotated evidence turns; hit rate measures whether any is returned. No reader or latency claim.", "",
             "| Dataset | Mode | Arm | Questions | Recall@1 | Recall@5 | Recall@10 | Hit@10 | MRR@10 | Empty | Keyword full |",
             "|---|---|---|---:|---:|---:|---:|---:|---:|---:|---:|"]
    for c in summary["cells"]:
        lines.append(f'| {c["dataset"]} | {c["mode"]} | {c["arm"]} | {c["questions"]} | {c["recall1"]:.6f} | {c["recall5"]:.6f} | {c["recall10"]:.6f} | {c["hit10"]:.6f} | {c["mrr10"]:.6f} | {c["empty"]} | {c["keywordFilled"]} |')
    lines += ["", "Every registered arm is retained. Datasets and match modes are not pooled.", ""]
    return "\n".join(lines)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("root", nargs="?", default="raw")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    root = Path(args.root)
    result = summarize(root)
    outputs = {root / "summary.json": json.dumps(result, indent=2) + "\n",
               root / "RESULTS.md": table(result)}
    for path, text in outputs.items():
        if args.check:
            if not path.exists() or path.read_text() != text:
                raise SystemExit("stale derived output: " + str(path))
        else:
            path.write_text(text)
    print(f'validated {result["queries"]} queries and {result["rankings"]} rankings')
