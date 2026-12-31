#!/usr/bin/env python3
"""Validate both frozen runs and derive results.json and table.md (PROTOCOL.md).

Re-derives the dev selection from the committed refusal bitmaps, independently of the
instrument's own selection line, and refuses to write anything if they disagree, if a run is
incomplete, or if the Java and application.yml defaults differ from the selected gemma cuts.
"""
import hashlib
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parent
REPO = ROOT.parent.parent
TIERS = ("gemma", "minilm")
COSINES = [(50 + i) / 100 for i in range(51)]
JACCARDS = [i * 5 / 100 for i in range(21)]
ARMS = ("exact-hash", "selected", "shared-0.85", "cosine-0.85")
OUTCOMES = ("admitted", "exact-duplicate", "semantic-refusal")
DUPLICATE_SOURCES = ("paws-wiki-validation", "mquake-cf-3k-v2")
WEIGHTS = {
    "gemma": "b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63",
    "minilm": "2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def stratum(pair):
    if pair["source"].startswith("snli"):
        return f"contradiction={str(pair['contradiction']).lower()}"
    if pair["source"].startswith("mquake"):
        return pair["rule"].removeprefix("mquake-")
    return f"duplicate={str(pair['duplicate']).lower()}"


def score_at(dev_rows, pairs, c, j):
    score = 0.0
    for source in DUPLICATE_SOURCES:
        rows = [r for r in dev_rows if pairs[r["id"]]["source"] == source]
        dup = [r for r in rows if pairs[r["id"]]["duplicate"]]
        other = [r for r in rows if not pairs[r["id"]]["duplicate"]]
        require(dup and other, f"empty dev stratum {source}")
        tpr = sum(bool(r["refused"][j] >> c & 1) for r in dup) / len(dup)
        fpr = sum(bool(r["refused"][j] >> c & 1) for r in other) / len(other)
        score += (tpr - fpr) / 2
    return score


def tied_jaccards(dev_rows, pairs, cos, best):
    """Jaccard cuts that score the same as the selection at its cosine (the tie-break decides)."""
    c = COSINES.index(cos)
    return [JACCARDS[j] for j in range(len(JACCARDS))
            if abs(score_at(dev_rows, pairs, c, j) - best) <= 1e-12]


def runner_up(dev_rows, pairs, cos):
    """The best other cosine cut and its best score over Jaccard cuts."""
    best = {c: max(score_at(dev_rows, pairs, i, j) for j in range(len(JACCARDS)))
            for i, c in enumerate(COSINES) if c != cos}
    c = max(best, key=lambda k: (best[k], k))
    return {"cosine": c, "score": round(best[c], 6)}


def select(dev_rows, pairs):
    best, chosen = None, None
    for c in range(len(COSINES) - 1, -1, -1):
        for j in range(len(JACCARDS) - 1, -1, -1):
            score = 0.0
            for source in DUPLICATE_SOURCES:
                rows = [r for r in dev_rows if pairs[r["id"]]["source"] == source]
                dup = [r for r in rows if pairs[r["id"]]["duplicate"]]
                other = [r for r in rows if not pairs[r["id"]]["duplicate"]]
                require(dup and other, f"empty dev stratum {source}")
                tpr = sum(bool(r["refused"][j] >> c & 1) for r in dup) / len(dup)
                fpr = sum(bool(r["refused"][j] >> c & 1) for r in other) / len(other)
                score += (tpr - fpr) / 2
            if best is None or score > best + 1e-12:
                best, chosen = score, (COSINES[c], JACCARDS[j])
    return chosen, best


def derive(records, pairs, pairs_bytes, tier, primary_cuts=None):
    require(records and records[0]["kind"] == "start", "missing start")
    require(records[-1]["kind"] == "complete", "incomplete run")
    start = records[0]
    require(start["tier"] == tier, "tier")
    require(start["pairsSha256"] == hashlib.sha256(pairs_bytes).hexdigest(), "pairs hash")
    require(re.fullmatch(r"[0-9a-f]{40}", start["source"]) is not None, "source head")
    for kind in ("start", "model", "runtime-artifacts", "selection", "complete"):
        require(sum(r["kind"] == kind for r in records) == 1, f"duplicate/missing {kind}")
    model = next(r for r in records if r["kind"] == "model")
    require(re.fullmatch(r"[0-9a-f]{64}", model["weightSha256"]) is not None, "model digest")
    if WEIGHTS[tier]:
        require(model["weightSha256"] == WEIGHTS[tier], "model digest changed")
    dev_ids = {i for i, p in pairs.items() if p["split"] == "dev"}
    held_ids = {i for i, p in pairs.items() if p["split"] == "heldout"}
    dev_rows = [r for r in records if r["kind"] == "dev"]
    require(sorted(r["id"] for r in dev_rows) == sorted(dev_ids), "dev rows")
    for r in dev_rows:
        require(len(r["refused"]) == len(JACCARDS), "bitmap shape")
        require(all(0 <= v < 2 ** len(COSINES) for v in r["refused"]), "bitmap range")
    (cos, jac), score = select(dev_rows, pairs)
    line = next(r for r in records if r["kind"] == "selection")
    require(abs(line["cosine"] - cos) < 1e-9 and abs(line["jaccard"] - jac) < 1e-9, "selection")
    require(abs(line["score"] - score) < 1e-9, "selection score")
    cuts = primary_cuts or (cos, jac)
    expected_arms = {
        "exact-hash": None,
        "selected": cuts,
        "shared-0.85": (0.85, 0.85),
        "cosine-0.85": (0.85, cuts[1]),
    }
    held = [r for r in records if r["kind"] == "heldout"]
    seen = set()
    counts = {}
    for r in held:
        key = (r["id"], r["arm"])
        require(r["id"] in held_ids and r["arm"] in ARMS and key not in seen, f"held row {key}")
        seen.add(key)
        arm_cuts = expected_arms[r["arm"]]
        if arm_cuts is None:
            require(r["cosine"] is None and r["jaccard"] is None, "exact arm cuts")
        else:
            require(abs(r["cosine"] - arm_cuts[0]) < 1e-9, "arm cosine")
            require(abs(r["jaccard"] - arm_cuts[1]) < 1e-9, "arm jaccard")
        require(r["outcome"] in OUTCOMES, "outcome")
        if r["arm"] == "exact-hash":
            require(r["outcome"] != "semantic-refusal", "gate off yet refused")
        pair = pairs[r["id"]]
        group = counts.setdefault((pair["source"], stratum(pair), r["arm"]), dict.fromkeys(OUTCOMES, 0))
        group[r["outcome"]] += 1
    require(len(seen) == len(held_ids) * len(ARMS), "held-out observations")
    done = records[-1]
    require(done["dev"] == len(dev_ids) and done["heldout"] == len(held_ids), "completion counts")
    require(done["heldoutObservations"] == len(seen), "completion observations")
    synthetic = [r for r in records if r["kind"] == "synthetic"]
    require(sorted((r["example"], r["arm"]) for r in synthetic)
            == [("ac2", "cosine-0.85"), ("ac2", "selected"), ("ac3", "cosine-0.85"), ("ac3", "selected")],
            "synthetic rows")
    return {
        "tier": tier,
        "model": start["model"],
        "weightSha256": model["weightSha256"],
        "source": start["source"],
        "devSelection": {"cosine": cos, "jaccard": jac, "score": round(score, 6),
                         "jaccardCutsTiedAtThisCosine": tied_jaccards(dev_rows, pairs, cos, score),
                         "runnerUpCosine": runner_up(dev_rows, pairs, cos)},
        "heldoutCuts": {"cosine": cuts[0], "jaccard": cuts[1]},
        "heldout": [
            {"source": s, "stratum": st, "arm": a, "n": sum(v.values()), **v}
            for (s, st, a), v in sorted(counts.items(), key=lambda kv: (kv[0][0], kv[0][1], ARMS.index(kv[0][2])))
        ],
        "synthetic": [
            {"example": r["example"], "arm": r["arm"], "embeddingCosine": round(r["embeddingCosine"], 4),
             "outcome": r["outcome"]}
            for r in sorted(synthetic, key=lambda r: (r["example"], r["arm"]))
        ],
    }


def check_defaults(cuts):
    java = (REPO / "memory-api/src/main/java/com/integrallis/memory/api/admission/AdmissionSettings.java").read_text()
    yml = (REPO / "memory-server/src/main/resources/application.yml").read_text()
    server = (REPO / "memory-server/src/main/java/com/integrallis/memory/server/MemoryServerConfig.java").read_text()
    for name, value in (("COSINE", cuts[0]), ("JACCARD", cuts[1])):
        found = re.search(rf"DEFAULT_NEAR_DUPLICATE_REJECTION_{name} = ([0-9.]+);", java)
        require(found and float(found.group(1)) == value, f"AdmissionSettings {name} default")
        lower = name.lower()
        found = re.search(rf"NEAR_DUPLICATE_REJECTION_{name}:([0-9.]+)\}}", yml)
        require(found and float(found.group(1)) == value, f"application.yml {lower} default")
        found = re.search(rf"near-duplicate-rejection\.{lower}:([0-9.]+)\}}", server)
        require(found and float(found.group(1)) == value, f"MemoryServerConfig {lower} default")


def pct(k, n):
    return f"{k}/{n} ({100 * k / n:.2f}%)"


def table(results):
    out = []
    for r in results:
        sel = r["devSelection"]
        out.append(f"## {r['tier']} (`{r['model']}`)\n")
        tied = sel["jaccardCutsTiedAtThisCosine"]
        out.append(f"Dev selection: cosine {sel['cosine']:.2f}, Jaccard {sel['jaccard']:.2f}, "
                   f"score {sel['score']:.4f}. At cosine {sel['cosine']:.2f} every Jaccard cut from "
                   f"{min(tied):.2f} to {max(tied):.2f} ({len(tied)} cuts) scores the same; the protocol's "
                   f"tie-break (higher Jaccard) picks {sel['jaccard']:.2f}. Held-out arms use cosine "
                   f"{r['heldoutCuts']['cosine']:.2f}, Jaccard {r['heldoutCuts']['jaccard']:.2f}.\n")
        out.append("| Source | Stratum | Arm | Admitted | Exact duplicates | Semantic refusals |")
        out.append("|---|---|---|---:|---:|---:|")
        for h in r["heldout"]:
            out.append(f"| {h['source']} | {h['stratum']} | {h['arm']} | {pct(h['admitted'], h['n'])} "
                       f"| {h['exact-duplicate']} | {pct(h['semantic-refusal'], h['n'])} |")
        out.append("\n| Synthetic example | Arm | Embedding cosine | Outcome |")
        out.append("|---|---|---:|---|")
        for s in r["synthetic"]:
            out.append(f"| {s['example']} | {s['arm']} | {s['embeddingCosine']:.4f} | {s['outcome']} |")
        out.append("")
    return "\n".join(out) + "\n"


def load(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines() if line.strip()]


def main():
    pairs_bytes = (ROOT / "pairs.json").read_bytes()
    pairs = {p["id"]: p for p in json.loads(pairs_bytes)}
    gemma = derive(load(ROOT / "raw/observations-gemma.jsonl"), pairs, pairs_bytes, "gemma")
    cuts = (gemma["devSelection"]["cosine"], gemma["devSelection"]["jaccard"])
    minilm = derive(load(ROOT / "raw/observations-minilm.jsonl"), pairs, pairs_bytes, "minilm", cuts)
    check_defaults(cuts)
    results = [gemma, minilm]
    (ROOT / "results.json").write_text(json.dumps({"defaults": {"cosine": cuts[0], "jaccard": cuts[1]},
                                                   "tiers": results}, indent=1) + "\n")
    (ROOT / "table.md").write_text(table(results))


if __name__ == "__main__":
    main()
