"""Independently verify complete frozen observations and regenerate the result files."""
import csv
import gzip
import itertools
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
RAW = HERE / "raw"


def structural(name, grouped):
    rows = json.loads((RAW / name).read_text())
    expected = set(itertools.product((1024, 4096), (False, True), ("append", "replace", "delete")))
    result = {}
    for row in rows:
        key = row["n"], row["incremental"], row["operation"]
        assert key in expected and key not in result, (name, key)
        assert row["grouped"] is grouped and row["writes"] == 32
        assert row["storedRecords"] == row["n"] + {"append": 32, "replace": 0, "delete": -32}[row["operation"]]
        assert all(isinstance(row[k], int) and row[k] > 0 for k in ("generations", "generationPayloadLengths", "puts", "putBytes"))
        result[key] = row
    assert set(result) == expected
    return result


before = structural("baseline.json", False)
after = structural("grouped.json", True)
comparisons = []
lines = ["# Regenerated results", "", "## Structural workload", "",
         "Payload bytes are summed generation file lengths, not physical filesystem writes.", "",
         "| N | Shipping | Operation | Generations before → grouped | Payload bytes before → grouped | Payload reduction | PUT bytes before → grouped | PUTs before → grouped |",
         "|---:|---|---|---:|---:|---:|---:|---:|"]
for key in sorted(before):
    b, a = before[key], after[key]
    publication_reduction = 1 - a["generations"] / b["generations"]
    payload_reduction = 1 - a["generationPayloadLengths"] / b["generationPayloadLengths"]
    assert publication_reduction >= .90 and payload_reduction >= .90, key
    comparisons.append(dict(n=key[0], incremental=key[1], operation=key[2],
                            generationReduction=publication_reduction,
                            payloadReduction=payload_reduction))
    lines.append(f'| {key[0]} | {"incremental" if key[1] else "full"} | {key[2]} | '
                 f'{b["generations"]} → {a["generations"]} | '
                 f'{b["generationPayloadLengths"]} → {a["generationPayloadLengths"]} | '
                 f'{payload_reduction:.4%} | {b["putBytes"]} → {a["putBytes"]} | '
                 f'{b["puts"]} → {a["puts"]} |')

fixtures = {"glove-100-angular": "544af1d5e84e112cd4749571dcfd8ca109818a572f850af75a3a09e093a953c4",
            "fashion-mnist-784-euclidean": "7f24e5122b71346346686a6ea80e08d9145b9c020f9f2db4c4c799dfcfc96a07"}
assert json.loads((RAW / "published-inputs.json").read_text()) == fixtures
states = ("seed", "append", "replace", "delete")
arms = ("control", "grouped", "control-cold", "grouped-cold")
cells = set(itertools.product(fixtures, ("false", "true"), states))
observations = {}
with (RAW / "published-observations.tsv").open() as stream:
    for row in csv.DictReader(stream, delimiter="\t"):
        key = row["dataset"], row["incremental"], row["state"]
        assert key in cells and key not in observations
        assert int(row["records"]) == (4096 if row["state"] in ("seed", "delete") else 4128)
        assert row["queries"] == "64" and row["parity"] == "PASS"
        observations[key] = row
assert set(observations) == cells
rankings = {}
with gzip.open(RAW / "published-rankings.tsv.gz", "rt") as stream:
    for row in csv.DictReader(stream, delimiter="\t"):
        cell = row["dataset"], row["incremental"], row["state"]
        key = *cell, int(row["query"]), row["arm"]
        assert cell in cells and 0 <= key[3] < 64 and key[4] in arms
        rank = int(row["rank"])
        assert 0 <= rank < 10
        hits = rankings.setdefault(key, {})
        assert rank not in hits
        identifier = int(row["id"].removeprefix("record-"))
        assert row["id"] == f"record-{identifier}"
        assert 0 <= identifier < (4096 if cell[2] == "seed" else 4128)
        assert cell[2] != "delete" or not 64 <= identifier < 96
        int(row["scoreBits"])  # Retained diagnostics; exact score bits are not the frozen gate.
        hits[rank] = row["id"]
assert len(rankings) == 16 * 64 * 4
for cell in cells:
    for query in range(64):
        reference = None
        for arm in arms:
            hits = rankings[(*cell, query, arm)]
            assert set(hits) == set(range(10)) and len(set(hits.values())) == 10
            ordered = [hits[rank] for rank in range(10)]
            if reference is None:
                reference = ordered
            else:
                assert ordered == reference, (cell, query, arm)

lines += ["", "## Published subset parity", "",
          "Both pinned datasets passed all four states in both shipping formats. Every stored vector",
          "and record was checked by the instrument; the retained rankings independently confirm",
          "all 4,096 query/arm rows (40,960 hits) match the control's ordered top-10 IDs.", "",
          "The comparison uses Memory's unit-vector/cosine contract for both datasets. It does not",
          "measure full-dataset retrieval quality, latency, or exact score-bit parity."]
(HERE / "RESULTS.md").write_text("\n".join(lines) + "\n")
(HERE / "summary.json").write_text(json.dumps({"structural": comparisons,
    "published": {"cells": len(cells), "queryArmRows": len(rankings),
                  "rankedHits": sum(len(v) for v in rankings.values()), "orderedIdParity": True}},
    indent=2, sort_keys=True) + "\n")
print("12 structural arms and 40,960 published ranked hits verified")
