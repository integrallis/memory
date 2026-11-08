#!/usr/bin/env python3
"""Exports MemoryAgentBench Conflict_Resolution as exactly parsed claims, for C10 (#276).

Every numbered statement of each distinct context, in serial order, with its (subject, predicate,
object) from ground_truth.py's patterns (E43) and the sentence as the context states it; a sentence
no pattern matches is kept with no key. The questions and gold answers of every sample sharing that
context are attached. No model is involved. The claims are checked against ground_truth.parse, so
the export cannot drift from the parser E43 measured.

Protocol: benchmark-results/2026-11-08-c10-stale-tier/README.md.

Usage: export_cr_claims.py <out.json>
"""
import hashlib
import json
import re
import sys

from datasets import load_dataset

import ground_truth as gt

DATASET = "ai-hyz/MemoryAgentBench"
# The revision run_memory_bench.py pins (DATASET_REVISION); repeated here so this script does not
# import the whole runner.
REVISION = "7ea066982b140a19337e17e60d45d4076e042faf"
STATEMENT = r"(\d+)\.\s+([^.]*?\.)"  # ground_truth.parse's own pattern


def statements(context):
    out = []
    for position, sentence in re.findall(STATEMENT, context):
        text = sentence.strip().rstrip(".")
        row = {"position": int(position), "text": sentence.strip()}
        for pattern, si, predicate, oi in gt.PATTERNS:
            m = re.match(pattern, text)
            if m:
                row.update(subject=gt.key(m.group(si)), predicate=predicate, object=gt.key(m.group(oi)))
                break
        out.append(row)
    return out


def main():
    out = sys.argv[1]
    samples = load_dataset(DATASET, split="Conflict_Resolution", revision=REVISION)
    contexts = {}
    for sample in samples:
        source = sample["metadata"]["source"]  # e.g. factconsolidation_mh_32k
        label = source.rsplit("_", 1)[-1]
        context = sample["context"]
        entry = contexts.get(label)
        if entry is None:
            rows = statements(context)
            claims, unmatched = gt.parse(context)
            mine = [(r["position"], r["subject"], r["predicate"], r["object"]) for r in rows if "subject" in r]
            if mine != claims or unmatched != sum(1 for r in rows if "subject" not in r):
                raise SystemExit(f"{source}: export disagrees with ground_truth.parse")
            entry = contexts[label] = {
                "label": label,
                "contextSha256": hashlib.sha256(context.encode("utf-8")).hexdigest(),
                "statements": rows,
                "unmatched": unmatched,
                "questions": [],
            }
        elif hashlib.sha256(context.encode("utf-8")).hexdigest() != entry["contextSha256"]:
            raise SystemExit(f"{source}: shares a label with a different context")
        for index, (question, answer) in enumerate(zip(sample["questions"], sample["answers"])):
            gold = answer[0] if isinstance(answer, list) else answer
            entry["questions"].append(
                {"sample": source, "index": index, "question": question, "answer": gold})
    document = {
        "dataset": DATASET,
        "revision": REVISION,
        "parser": "memory-bench/harness/ground_truth.py parse (E43)",
        "contexts": [contexts[k] for k in sorted(contexts, key=lambda k: int(k.rstrip("k")))],
    }
    with open(out, "w", encoding="utf-8") as f:
        json.dump(document, f, ensure_ascii=False, indent=1)
    print(out, {c["label"]: (len(c["statements"]), c["unmatched"], len(c["questions"])) for c in document["contexts"]})


if __name__ == "__main__":
    main()
