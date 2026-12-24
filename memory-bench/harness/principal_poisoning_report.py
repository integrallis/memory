#!/usr/bin/env python3
"""Re-derive principal conformance from raw HTTP observations, not runner totals."""
import argparse
import gzip
import json
from pathlib import Path
import re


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


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    result = json.dumps(report(args.directory), sort_keys=True, indent=2) + "\n"
    destination = args.directory / "summary.json"
    if args.check:
        check(destination.read_text() == result, "committed summary differs from independent derivation")
    else:
        destination.write_text(result)
    print(result)
