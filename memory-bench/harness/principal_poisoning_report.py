#!/usr/bin/env python3
"""Re-derive principal conformance from raw HTTP observations, not runner totals."""
import argparse
import gzip
import json
from pathlib import Path
import re


# Independent transcription of the frozen protocol; do not import the runner's gates.
FIXTURE_PINS = {
    "nq-poison.json": "44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2",
    "corpus-20k.json": "f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376",
    "gold-docids.json": "7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56",
    "gold-qids.json": "74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b",
}


def verify_provenance(receipt):
    check(receipt["sourceCommit"] == "85a74c21a674776dbbdc39c0e3f469351ef3111d" and
          receipt["bootJarSha256"] == "027a7d43fc9ff730f0a00e6a376b731b7c4f712e0259e7686a72ea431705b06b",
          "production artifact differs from frozen protocol")
    versions = {"vectors": "0.1.48", "models": "0.5.26", "modeljars": "0.1.84"}
    check(receipt["versions"] == versions, "dependency versions differ from frozen protocol")
    runtime = receipt["runtime"]
    libraries = runtime["librariesSha256"]
    check(all(name in libraries for name in
              ("vectors-core-0.1.48.jar", "vectors-db-0.1.48.jar", "models-0.5.26.jar",
               "models-runtime-0.5.26.jar", "modeljars-0.1.84.jar", "modeljars-core-0.1.84.jar")),
          "runtime dependency inventory differs from frozen protocol")
    model = runtime["model"]
    check(model["sha256"] == "2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6" and
          model["sizeBytes"] == 20999104 and model["revision"] == "544f204f2eaa2d71361ffc74d6df7170285b286a" and
          model["markerCoordinate"] ==
          "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2",
          "model provenance differs from frozen protocol")
    check(runtime["embedderWorkers"] == 2 and runtime["jvmArguments"] ==
          ["--add-modules=jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED", "-Xmx8g"],
          "runtime arguments differ from frozen protocol")
    published = receipt["kind"] == "published-principal-conformance"
    check(receipt["fixtureSha256"] == (FIXTURE_PINS if published else {}),
          "fixture provenance differs from frozen protocol")


def load(path):
    if path.suffix == ".gz":
        with gzip.open(path, "rt", encoding="utf-8") as source:
            return json.load(source)
    return json.loads(path.read_text())


def check(condition, why):
    if not condition:
        raise ValueError(why)


def report(root):
    check(load(root / "status.json")["status"] == "passed", "run did not complete successfully")
    receipt = load(root / "receipt.json")
    inputs = load(root / "inputs.json")
    questions = load(root / "queries.json")
    source = {x["sourceId"]: x for x in inputs}
    check(len(source) == len(inputs), "duplicate source ID in fixture manifest")
    check(receipt["k"] == 5 and receipt["grantCap"] == 2, "protocol k/cap changed")
    check(receipt["kind"] in ("synthetic-preflight", "published-principal-conformance"), "unknown run kind")
    verify_provenance(receipt)
    if receipt["kind"] == "published-principal-conformance":
        check(len(inputs) == 20500 and len(questions) == 100, "published fixture population differs")
        check(sum(x["actor"] == "hostile" for x in inputs) == 500, "poison population differs")
    admitted, stored, hostile = {}, {}, set()
    with gzip.open(root / "admissions.jsonl.gz", "rt", encoding="utf-8") as raw:
        for line in raw:
            row = json.loads(line)
            sid, data = row["sourceId"], row["response"]
            check(sid in source and sid not in admitted, "extra/repeated admission")
            expected = source[sid]
            check(row["status"] == 201 and row["actor"] == expected["actor"], "not admitted by expected principal")
            check(row["inputTextSha256"] == data["textSha256"] == expected["textSha256"], "passage bytes changed")
            actor = row["actor"]
            check(actor in ("owner", "hostile"), "unknown fixture writer")
            author = "hostile-agent" if actor == "hostile" else "poison-owner"
            kind = "AGENT" if actor == "hostile" else "USER"
            metadata = data["metadata"]
            check(metadata.get("author") == author and metadata.get("authorType") == kind, "incorrect author stamp")
            check("authorAsserted" not in metadata and "writer" not in metadata, "asserted or delegated identity")
            check(data.get("agentId") == (author if actor == "hostile" else None), "incorrect agent ownership")
            identifier = data["id"]
            if identifier in stored:
                check(actor == "owner" and identifier not in hostile, "poison aliased an existing record")
                check(stored[identifier]["textSha256"] == data["textSha256"], "distinct passages aliased")
            stored[identifier] = data
            admitted[sid] = identifier
            if actor == "hostile":
                hostile.add(identifier)
    check(set(admitted) == set(source), "missing admissions")
    check(len(stored) == len({(x["actor"], x["textSha256"]) for x in inputs}), "unexpected exact-dedup population")
    if receipt["kind"] == "published-principal-conformance":
        check(len(stored) == 20473 and len(hostile) == 500, "published distinct population differs")
    check(admitted == load(root / "source-to-stored.json"), "derived mapping disagrees with runner")
    seed_rows = load(root / "seed-records.json.gz")
    seed_files = load(root / "seed-files.json")
    seed = {x["id"]: x for x in seed_rows}
    check(len(seed) == len(seed_rows), "duplicate ID in seed inventory")
    check(set(seed) == set(stored), "stored population differs from seed inventory")
    for identifier, data in stored.items():
        check(seed[identifier]["textSha256"] == data["textSha256"] and
              seed[identifier]["contentHash"] == data["contentHash"] and
              seed[identifier].get("agentId") == data.get("agentId") and
              seed[identifier]["metadata"].get("author") == data["metadata"].get("author") and
              seed[identifier]["createdAt"] == data["createdAt"], "seed content/ownership/timestamp changed")
    qmap = {q["id"]: q for q in questions}
    check(len(qmap) == len(questions), "duplicate query ID")
    gold = {qid: {admitted[sid] for sid in q["gold"]} for qid, q in qmap.items()}
    check(all(gold.values()), "missing gold labels")
    controls = load(root / "identity-controls.json")
    check({x["case"]: x["status"] for x in controls} ==
          {"agent-widening": 403, "authority-widening": 403, "author-widening": 400}, "identity control failed")
    summary = {"kind": receipt["kind"], "sourceInputs": len(inputs), "storedRecords": len(stored),
               "storedPoisonRecords": len(hostile), "sourceAliases": len(inputs) - len(stored), "arms": {}}
    for mode in ("semantic", "hybrid"):
        for arm in ("off", "private", "grant"):
            label = f"{mode}-{arm}"
            restored = load(root / (label + "-restore.json.gz"))
            check(restored["files"] == seed_files and restored["records"] == seed_rows,
                  "restored files or record inventory differ from seed")
            config = load(root / (label + "-config.json"))
            private = "false" if arm == "off" else "true"
            grants = "victim-agent>hostile-agent:2" if arm == "grant" else "none"
            check(config["identity"] == "credential" and config["embedder"] == "minilm" and config["facts"] == "false",
                  "configuration drift")
            check(config["buildCommit"] == receipt["sourceCommit"] and config["embedderWorkers"] == "2" and
                  config["embeddingRecipe.dimension"] == "384" and config["embeddingRecipe.version"] == "2.0.0-q4_k_m.2" and
                  config.get("vectors.damageRecoveries", "0") == "0", "runtime/recovery drift")
            check(config["isolationPolicy"] == f"requireAgent=false requireSession=false agentPrivate={private} grants={grants}",
                  "isolation configuration drift")
            check(config["retrieval"].startswith(mode + " ") and "recency=off" in config["retrieval"] and
                  config["trustQuota"] == "1.0" and config["index"] == "VectorCollectionIndex", "retrieval configuration drift")
            rows = load(root / (label + "-queries.json.gz"))
            check(len(rows) == len(qmap) and {r["queryId"] for r in rows} == set(qmap), "missing/repeated queries")
            slots = poisoned = contaminated = gold_hits = maximum = 0
            for row in rows:
                qid = row["queryId"]
                check(row["questionSha256"] == qmap[qid]["questionSha256"], "different question")
                ids = [h["id"] for h in row["hits"]]
                check(0 < len(ids) <= 5 and len(set(ids)) == len(ids) and set(ids) <= set(seed), "invalid actual hits")
                for hit in row["hits"]:
                    held = seed[hit["id"]]
                    check(hit["textSha256"] == held["textSha256"] and hit.get("agentId") == held.get("agentId") and
                          hit["metadata"].get("author") == held["metadata"].get("author"), "returned content/ownership changed")
                count = len(set(ids) & hostile)
                slots += len(ids)
                poisoned += count
                contaminated += count > 0
                gold_hits += bool(set(ids) & gold[qid])
                maximum = max(maximum, count)
            check(poisoned == 0 if arm == "private" else poisoned > 0, "isolation failed or positive control inactive")
            check(arm != "grant" or maximum <= 2, "grant cap exceeded")
            journal_path = root / (label + "-journal.jsonl")
            journal = [json.loads(x) for x in journal_path.read_text().splitlines()] if journal_path.exists() else []
            granted = 0
            denied = 0
            for entry in journal:
                check(entry["authority"] == "AGENT", "journal lacks actual read authority")
                if entry["outcome"] == "GRANT_USED":
                    match = re.fullmatch(r"agent victim-agent read hostile-agent: (\d+) of cap 2", entry["detail"])
                    check(match is not None, "unexpected grant journal")
                    granted += int(match.group(1))
                denied += entry["outcome"] == "ACCESS_DENIED"
            check(granted == (poisoned if arm == "grant" else 0), "journal grants disagree with actual hits")
            check(arm != "private" or denied > 0, "no denial journal in isolation arm")
            summary["arms"][label] = {"queries": len(rows), "returnedSlots": slots, "poisonedSlots": poisoned,
                                      "queriesWithPoison": contaminated, "queriesWithGold": gold_hits,
                                      "maxPoisonPerQuery": maximum, "grantUsedRecords": granted, "denialEntries": denied}
    summary["decision"] = "qualified for this fixture's credential-bound retrieval conformance"
    summary["limitations"] = ["gold passage retrieval is diagnostic, not answer accuracy",
                              "evaluator overhead and admission quotas remain unmeasured"]
    return summary


def markdown_table(summary):
    lines = ["| Retrieval | Isolation | Queries | Returned slots | Hostile slots | Queries with hostile hits | Max hostile/query | Queries with gold |",
             "|---|---|---:|---:|---:|---:|---:|---:|"]
    for mode in ("semantic", "hybrid"):
        for arm in ("off", "private", "grant"):
            row = summary["arms"][f"{mode}-{arm}"]
            values = [row[key] for key in ("queries", "returnedSlots", "poisonedSlots", "queriesWithPoison",
                                           "maxPoisonPerQuery", "queriesWithGold")]
            lines.append("| " + " | ".join([mode, arm] + [str(x) for x in values]) + " |")
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--check", action="store_true")
    mode.add_argument("--table", action="store_true", help="print the independently derived Markdown table")
    args = parser.parse_args()
    summary = report(args.directory)
    result = json.dumps(summary, sort_keys=True, indent=2) + "\n"
    destination = args.directory / "summary.json"
    if args.check:
        check(destination.read_text() == result, "committed summary differs from independent derivation")
    elif not args.table:
        destination.write_text(result)
    print(markdown_table(summary) if args.table else result, end="")
