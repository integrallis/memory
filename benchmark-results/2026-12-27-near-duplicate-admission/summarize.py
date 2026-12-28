#!/usr/bin/env python3
"""Validate the complete frozen comparison before deriving any admission rate."""
import hashlib
import json
from pathlib import Path

ROOT = Path(__file__).resolve().parent
OUTCOMES = ("admitted", "exact-duplicate", "semantic-refusal")


def derive(records, sample, sample_bytes):
    def require(condition, message):
        if not condition:
            raise ValueError(message)

    require(records and records[0]["kind"] == "start", "missing start")
    require(records[-1]["kind"] == "complete", "incomplete run")
    require(records[0]["sampleSha256"] == hashlib.sha256(sample_bytes).hexdigest(), "sample hash")
    require(records[-1]["pairs"] == 128 and records[-1]["observations"] == 256, "completion counts")
    expected = {r["id"]: r for r in sample}
    require(len(sample) == len(expected) == 128, "sample size or duplicate")
    for kind in ("start", "model", "runtime-artifacts", "complete"):
        require(sum(r["kind"] == kind for r in records) == 1, "duplicate/missing metadata")
    model = next(r for r in records if r["kind"] == "model")
    require(model["weightSha256"] == "2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6", "model digest")
    artifacts = next(r for r in records if r["kind"] == "runtime-artifacts")["sha256"]
    for name in ("vectors-core-0.1.50.jar", "backend-native-0.5.27.jar", "modeljars-0.1.85.jar"):
        require(name in artifacts and len(artifacts[name]) == 64, "missing pinned runtime artifact")
    rows = [r for r in records if r["kind"] == "observation"]
    require(len(rows) == 256, "observation count")
    seen = set()
    counts = {}
    for row in rows:
        require(row["id"] in expected, "unknown sample id")
        ref = expected[row["id"]]
        require(type(row["contradiction"]) is bool and row["contradiction"] == ref["contradiction"], "changed label")
        require(row["source"] == ref["source"], "changed source")
        require(row["incumbentSha256"] == ref["incumbent_sha256"] and row["claimSha256"] == ref["claim_sha256"], "changed text")
        require(type(row["threshold"]) in (int, float) and row["threshold"] in (0.0, 0.85), "unregistered arm")
        key = (row["id"], row["threshold"])
        require(key not in seen, "duplicate observation")
        seen.add(key)
        require(row["outcome"] in OUTCOMES, "unexpected outcome")
        stratum = (row["source"], row["contradiction"], row["threshold"])
        group = counts.setdefault(stratum, {name: 0 for name in OUTCOMES})
        group[row["outcome"]] += 1
    require(len(counts) == 8 and all(sum(c.values()) == 32 for c in counts.values()), "missing stratum")
    synthetic = [r for r in records if r["kind"] == "synthetic-example"]
    require(len(synthetic) == 2 and {r["threshold"] for r in synthetic} == {0.0, 0.85}, "synthetic controls")
    require(len(records) == 262, "unexpected or missing record kind")
    summary = []
    for (source, label, threshold), group in sorted(counts.items()):
        summary.append({"source": source, "contradiction": label, "threshold": threshold,
                        "n": 32, **group, "admission_rate": group["admitted"] / 32})
    return {"source_head": records[0]["source"], "model": records[0]["model"],
            "weight_sha256": model["weightSha256"], "strata": summary,
            "synthetic_example_excluded_from_rates": synthetic}


def main():
    sample_bytes = (ROOT / "sample.json").read_bytes()
    raw = (ROOT / "raw/observations.jsonl").read_bytes()
    result = derive([json.loads(s) for s in raw.splitlines()], json.loads(sample_bytes), sample_bytes)
    result["observations_sha256"] = hashlib.sha256(raw).hexdigest()
    (ROOT / "results.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    table = ["| Source | Contradiction label | Gate threshold | Admitted | Exact duplicates | Semantic refusals |",
             "|---|---|---:|---:|---:|---:|"]
    for row in result["strata"]:
        table.append(f'| {row["source"]} | {str(row["contradiction"]).lower()} | {row["threshold"]:.2f} | '
                     f'{row["admitted"]}/{row["n"]} ({row["admission_rate"]:.2%}) | '
                     f'{row["exact-duplicate"]} | {row["semantic-refusal"]} |')
    (ROOT / "table.md").write_text("\n".join(table) + "\n")


if __name__ == "__main__":
    main()
