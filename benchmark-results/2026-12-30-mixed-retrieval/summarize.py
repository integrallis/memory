"""Validate the frozen matrix and independently score the retained paragraph identities."""
import hashlib
import itertools
import json
import math
from pathlib import Path
import random
import re
import statistics

HERE = Path(__file__).resolve().parent
MODEL = "org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1"
DATASETS = {
    "hotpotqa": "3ad9c0bcbf93f41d7004ca6007049c904d2605046b314a2f7ecfb379c64cba6d",
    "musique": "98ed4e21d3076532f6388d42320fb809599c63a0d8dffca8ece5e41922be6b46",
    "2wikimultihop": "895cba294064df0c3302c76847b1fc08d99b5619f7663dfaa3b65cd780f1cac4",
}
CHANNELS = ["hybrid", "semantic", "lexical"]
BASE = dict(semanticEnabled=True, lexicalEnabled=True, similarityFloor=0.0, overFetch=4,
            fusionSmoothing=1, recencyEnabled=True, semanticWeight=0.8, diversityEnabled=False,
            diversityLambda=0.7, importanceWeight=0.0, graphHops=0, narrateExpansion=True,
            difficultyGateThreshold=0.0, trustQuota=1.0, fusionType="RRF", profileCapTokens=0,
            profileCadence=0, sourceChannel=False, temporalWindow=False, entityBoost=False)
SETTINGS = {"hybrid": BASE, "semantic": dict(BASE, lexicalEnabled=False),
            "lexical": dict(BASE, semanticEnabled=False)}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(value, size=64):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{" + str(size) + "}", value) is not None


def file_sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def id_set(values):
    require(isinstance(values, list) and all(digest(v) for v in values), "invalid paragraph identities")
    require(len(values) == len(set(values)), "duplicate paragraph identities")
    return set(values)


def validate(rows):
    require(len(rows) == 11402, "wrong total row count")
    start, end = rows[0], rows[-1]
    require(start.get("kind") == "start" and end.get("kind") == "complete", "missing boundary markers")
    for key, value in dict(model=MODEL, dimension=768, prefixes="none", seeds=[1, 2, 3], k=5,
                           questionsPerSource=200, touch=False, reranker="off", recencyLookahead=9,
                           settings=SETTINGS, protocolSha256=file_sha(HERE / "PROTOCOL.md")).items():
        require(start.get(key) == value, "changed configuration: " + key)
    require(digest(start.get("sourceCommit"), 40), "missing source commit")
    require(digest(start.get("cacheSha256")), "invalid cache digest")
    artifacts = start.get("runtimeArtifacts")
    require(isinstance(artifacts, dict) and artifacts and all(digest(h) for h in artifacts.values()),
            "missing runtime artifact hashes")
    require(end.get("observations") == 10800 and end.get("cacheSha256") == start["cacheSha256"],
            "incomplete run or mutated cache")
    require(set(start.get("datasets", {})) == set(DATASETS), "wrong datasets")
    for source, expected in DATASETS.items():
        require(start["datasets"][source].get("sha256") == expected, "changed dataset")
    documents = id_set(start.get("documentIds"))
    require(documents, "empty corpus")
    source_ids = start.get("sourceIds", {})
    require(set(source_ids) == set(DATASETS), "missing source memberships")
    source_ids = {s: id_set(ids) for s, ids in source_ids.items()}
    require(all(source_ids.values()) and set.union(*source_ids.values()) == documents,
            "invalid corpus membership")
    questions, observations = {}, {}
    for row in rows[1:-1]:
        source, ident = row.get("source"), row.get("id")
        require(source in DATASETS and isinstance(ident, str) and ident.strip(), "invalid question identity")
        if row.get("kind") == "question":
            key = source, ident
            require(key not in questions and digest(row.get("textSha256")), "duplicate or invalid question")
            gold = id_set(row.get("gold"))
            require(gold and gold <= source_ids[source], "gold outside its corpus")
            questions[key] = gold
        elif row.get("kind") == "observation":
            channel, arm, seed = row.get("channel"), row.get("arm"), row.get("seed")
            require(channel in CHANNELS and arm in ["G", "O"] and type(seed) is int and seed in [1, 2, 3],
                    "invalid arm")
            key = source, ident, channel, arm, seed
            require(key not in observations, "duplicate observation")
            returned = row.get("returned")
            ids = id_set(returned)
            require(len(ids) <= 5 and ids <= (documents if arm == "G" else source_ids[source]),
                    "invalid returned paragraph set")
            observations[key] = returned
        else:
            raise ValueError("unknown or repeated boundary row")
    for source in DATASETS:
        require(sum(s == source for s, _ in questions) == 200, "incomplete question denominator")
    expected = {(s, q, c, a, n) for s, q in questions
                for c, a, n in itertools.product(CHANNELS, ["G", "O"], [1, 2, 3])}
    require(set(observations) == expected, "incomplete or foreign observation matrix")
    return start, source_ids, questions, observations


def score(returned, gold):
    return len(set(returned) & gold) / len(gold), next(
        (1 / (i + 1) for i, d in enumerate(returned) if d in gold), 0.0)


def interval(differences, samples):
    rng = random.Random(288)
    means = sorted(statistics.fmean(rng.choices(differences, k=len(differences))) for _ in range(samples))
    return [means[math.floor(0.025 * samples)], means[math.ceil(0.975 * samples) - 1]]


def decision(results):
    primary = [r for r in results if r["channel"] == "hybrid"]
    require(len(primary) == 3, "missing primary rows")
    if any(r["intrusion"] < 0.01 for r in primary):
        return "no-data"
    return "oracle-headroom" if sum(r["deltaInterval"][0] > 0 for r in primary) >= 2 else "null"


def aggregate(data, bootstrap_samples=10000):
    start, source_ids, questions, observations = data
    results = []
    for source in sorted(DATASETS):
        ids = sorted(q for s, q in questions if s == source)
        for channel in CHANNELS:
            item = {"source": source, "channel": channel, "questions": len(ids)}
            values, ranks = {}, {}
            for arm in ["G", "O"]:
                values[arm], ranks[arm] = {}, {}
                seed_means = []
                mrr = []
                for seed in [1, 2, 3]:
                    scores = []
                    for q in ids:
                        returned = observations[source, q, channel, arm, seed]
                        recall, rr = score(returned, questions[source, q])
                        values[arm][q, seed] = recall
                        ranks[arm][q, seed] = returned
                        scores.append(recall)
                        mrr.append(rr)
                    seed_means.append(statistics.fmean(scores))
                item[arm] = {"recall": statistics.fmean(seed_means), "mrr": statistics.fmean(mrr),
                             "seedRecall": seed_means,
                             "queriesWithDifferentSeedRankings": sum(
                                 any(ranks[arm][q, s] != ranks[arm][q, 1] for s in [2, 3]) for q in ids)}
            differences = [statistics.fmean(values["O"][q, s] - values["G"][q, s] for s in [1, 2, 3]) for q in ids]
            item["delta"] = statistics.fmean(differences)
            item["deltaInterval"] = interval(differences, bootstrap_samples)
            global_ids = [d for q in ids for s in [1, 2, 3] for d in ranks["G"][q, s]]
            item["returnedSlots"] = len(global_ids)
            item["intrusion"] = (sum(d not in source_ids[source] for d in global_ids) / len(global_ids)
                                 if global_ids else 0.0)
            results.append(item)
    return {"sourceCommit": start["sourceCommit"], "cacheSha256": start["cacheSha256"],
            "protocolSha256": start["protocolSha256"], "model": start["model"],
            "datasets": start["datasets"], "settings": start["settings"],
            "documentCount": len(start["documentIds"]),
            "perSourceDocuments": {s: len(v) for s, v in source_ids.items()},
            "sharedAcrossSources": sum(sum(d in ids for ids in source_ids.values()) > 1
                                       for d in start["documentIds"]),
            "decision": decision(results), "bootstrapSamples": bootstrap_samples, "results": results}


def main():
    raw = HERE / "raw/observations.jsonl"
    rows = [json.loads(line) for line in raw.read_text().splitlines()]
    result = aggregate(validate(rows))
    result["rawSha256"] = file_sha(raw)
    (HERE / "results.json").write_text(json.dumps(result, indent=2, sort_keys=True) + "\n")
    lines = ["# Mixed-source retrieval results", "", "Generated from retained returned and gold paragraph IDs.", "",
             "Decision: **" + result["decision"] + "**. Only hybrid recall enters the frozen decision rule.", "",
             "| Source | Channel | G R@5 | O R@5 | G MRR | O MRR | O − G | Paired interval | G foreign slots |",
             "|---|---|---:|---:|---:|---:|---:|---|---:|"]
    for r in result["results"]:
        lo, hi = r["deltaInterval"]
        lines.append(f"| {r['source']} | {r['channel']} | {r['G']['recall']:.6f} | {r['O']['recall']:.6f} | "
                     f"{r['G']['mrr']:.6f} | {r['O']['mrr']:.6f} | {r['delta']:+.6f} | "
                     f"[{lo:+.6f}, {hi:+.6f}] | {r['intrusion']:.6f} |")
    lines += ["", "Three ingest-order seeds; paired bootstrap over questions after averaging each query's seed differences.",
              "Full seed results and corpus counts are in results.json. No generation quality or performance claim."]
    (HERE / "table.md").write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
