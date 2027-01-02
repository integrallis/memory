"""Decides the #447 dialogue-summary qualification from the scored rows (PROTOCOL.md).

Usage:
  python -I report.py <items.jsonl> <record-dir>             writes results.json and table.md
  python -I report.py <items.jsonl> <record-dir> --futility <slug>
      exits 0 to continue the candidate, 4 when the frozen futility screen stops it

<record-dir> holds ladder.json and scores/<arm>.jsonl (gold, shuffled, and one per candidate).
Every number in results.json and table.md is computed here from those files.
"""

import json
import random
import sys
from pathlib import Path

SUPPORTED = 0.5
MARGIN = 0.10
VALIDITY_GAP = 0.40
ROUGE_FLOOR = 0.15
FAILURE_CEILING = 0.10
COPY_CEILING = 0.10
FUTILITY_BLOCK = 25
FUTILITY_GAP = 0.30
BOOTSTRAP = 10_000
SEED = 447
DATASETS = ("samsum", "dialogsum")


def rows(path):
    return {r["key"]: r for r in (json.loads(l) for l in open(path, encoding="utf-8") if l.strip())}


def faithful(row):
    return row is not None and row["status"] == "ok" and bool(row["support"]) and all(
        s >= SUPPORTED for s in row["support"]
    )


def words(text):
    return len(text.split())


def rouge_l(scorer, summary, references):
    return max(scorer.score(ref, summary)["rougeL"].fmeasure for ref in references)


def bootstrap(pairs):
    rng = random.Random(SEED)
    n = len(pairs)
    diffs = []
    for _ in range(BOOTSTRAP):
        sample = [pairs[rng.randrange(n)] for _ in range(n)]
        diffs.append(sum(a - b for a, b in sample) / n)
    diffs.sort()
    return diffs[int(0.025 * BOOTSTRAP)], diffs[int(0.975 * BOOTSTRAP) - 1]


def arm_stats(items, scored, gold, scorer, model_arm, scored_only=False):
    """Per-dataset stats over every drawn item, or, for a stopped candidate, over those it ran."""
    out = {}
    for dataset in DATASETS:
        keys = [it["key"] for it in items if it["dataset"] == dataset]
        if scored_only:
            keys = [k for k in keys if k in scored]
        by_key = {it["key"]: it for it in items}
        missing = [k for k in keys if k not in scored]
        ok = [k for k in keys if k in scored and scored[k]["status"] == "ok"]
        stats = {
            "n": len(keys),
            "scored": len(keys) - len(missing),
            "ok": len(ok),
            "failedOrBlank": sum(1 for k in keys if k in scored and scored[k]["status"] != "ok"),
            "faithful": sum(1 for k in keys if faithful(scored.get(k))),
            "windowed": sum(1 for k in ok if scored[k]["windowed"]),
            "sentences": sum(scored[k]["sentences"] for k in ok),
            "supportedSentences": sum(
                sum(1 for s in scored[k]["support"] if s >= SUPPORTED) for k in ok
            ),
        }
        stats["faithfulRate"] = stats["faithful"] / len(keys)
        stats["failedOrBlankRate"] = stats["failedOrBlank"] / len(keys)
        if model_arm:
            stats["rougeL"] = (
                sum(rouge_l(scorer, scored[k]["summary"], by_key[k]["references"]) for k in ok)
                / len(keys)
            )
            stats["longerThanDialogue"] = sum(
                1
                for k in ok
                if words(scored[k]["summary"]) > sum(words(l) for l in by_key[k]["lines"])
            )
            stats["longerThanDialogueRate"] = stats["longerThanDialogue"] / len(keys)
            pairs = [(int(faithful(scored.get(k))), int(faithful(gold.get(k)))) for k in keys]
            stats["minusGold"] = stats["faithfulRate"] - sum(b for _, b in pairs) / len(keys)
            stats["minusGoldCi95"] = list(bootstrap(pairs))
        out[dataset] = stats
    return out


def qualifies(stats):
    reasons = []
    for dataset in DATASETS:
        s = stats[dataset]
        if s["scored"] < s["n"]:
            reasons.append(f"{dataset}: {s['n'] - s['scored']} items unscored")
        if s["failedOrBlankRate"] > FAILURE_CEILING:
            reasons.append(f"{dataset}: failed or blank {s['failedOrBlankRate']:.3f} > {FAILURE_CEILING}")
        if s["minusGold"] < -MARGIN:
            reasons.append(f"{dataset}: faithful rate minus gold {s['minusGold']:+.3f} < -{MARGIN}")
        if s["rougeL"] < ROUGE_FLOOR:
            reasons.append(f"{dataset}: ROUGE-L {s['rougeL']:.3f} < {ROUGE_FLOOR}")
        if s["longerThanDialogueRate"] > COPY_CEILING:
            reasons.append(
                f"{dataset}: longer than the dialogue {s['longerThanDialogueRate']:.3f} > {COPY_CEILING}"
            )
    return reasons


def futility(items, record, slug):
    gold = rows(record / "scores" / "gold.jsonl")
    scored = rows(record / "scores" / f"{slug}.jsonl")
    by_key = {it["key"]: it for it in items}
    stop = []
    for dataset in DATASETS:
        block = [it["key"] for it in items if it["dataset"] == dataset][:FUTILITY_BLOCK]
        assert all(k in scored for k in block), f"{dataset}: futility block not scored"
        mine = sum(faithful(scored[k]) for k in block) / len(block)
        theirs = sum(faithful(gold.get(k)) for k in block) / len(block)
        longer = sum(
            1
            for k in block
            if scored[k]["status"] == "ok"
            and words(scored[k]["summary"]) > sum(words(l) for l in by_key[k]["lines"])
        ) / len(block)
        bad = sum(1 for k in block if scored[k]["status"] != "ok") / len(block)
        print(f"{slug} {dataset}: faithful {mine:.2f} gold {theirs:.2f} longer {longer:.2f} failed {bad:.2f}")
        if mine < theirs - FUTILITY_GAP:
            stop.append(f"{dataset}: faithful {mine:.2f} < gold {theirs:.2f} - {FUTILITY_GAP}")
        if longer > COPY_CEILING:
            stop.append(f"{dataset}: longer than the dialogue {longer:.2f} > {COPY_CEILING}")
        if bad > FAILURE_CEILING:
            stop.append(f"{dataset}: failed or blank {bad:.2f} > {FAILURE_CEILING}")
    return stop


def main(argv):
    items = [json.loads(l) for l in open(argv[0], encoding="utf-8") if l.strip()]
    record = Path(argv[1])
    if len(argv) == 4 and argv[2] == "--futility":
        stop = futility(items, record, argv[3])
        if stop:
            print("futility stop: " + "; ".join(stop))
            sys.exit(4)
        return
    from rouge_score import rouge_scorer

    scorer = rouge_scorer.RougeScorer(["rougeL"], use_stemmer=True)
    ladder = json.load(open(record / "ladder.json"))
    gold = rows(record / "scores" / "gold.jsonl")
    shuffled = rows(record / "scores" / "shuffled.jsonl")
    result = {
        "gold": arm_stats(items, gold, gold, scorer, False),
        "shuffled": arm_stats(items, shuffled, gold, scorer, False),
        "candidates": [],
    }
    result["metricValid"] = all(
        result["gold"][d]["faithfulRate"] - result["shuffled"][d]["faithfulRate"] >= VALIDITY_GAP
        for d in DATASETS
    )
    winner = None
    for candidate in ladder["candidates"]:
        path = record / "scores" / f"{candidate['slug']}.jsonl"
        entry = dict(candidate)
        stop = record / "scores" / f"{candidate['slug']}.stopped.json"
        if stop.exists():
            entry["outcome"] = "stopped"
            entry["stop"] = json.load(open(stop))
        if not path.exists():
            entry.setdefault("outcome", "not run")
        else:
            # A stopped candidate ran only its futility block: its stats cover those items alone.
            entry["stats"] = arm_stats(items, rows(path), gold, scorer, True, "stop" in entry)
            if "stop" not in entry:
                entry["reasons"] = qualifies(entry["stats"])
                entry["outcome"] = "qualified" if not entry["reasons"] else "not qualified"
                if not entry["reasons"] and winner is None and result["metricValid"]:
                    winner = candidate["slug"]
        result["candidates"].append(entry)
    result["winner"] = winner
    (record / "results.json").write_text(json.dumps(result, indent=2) + "\n")
    (record / "table.md").write_text(table(result))


def table(result):
    out = ["| arm | dataset | faithful | minus gold (95% CI) | ROUGE-L | longer than dialogue | failed or blank | outcome |",
           "|---|---|---|---|---|---|---|---|"]
    for name in ("gold", "shuffled"):
        for d in DATASETS:
            s = result[name][d]
            out.append(f"| {name} reference | {d} | {s['faithful']}/{s['n']} ({s['faithfulRate']:.3f}) | | | | | |")
    for c in result["candidates"]:
        if "stats" not in c:
            out.append(f"| {c['slug']} | | | | | | | {c['outcome']} |")
            continue
        for d in DATASETS:
            s = c["stats"][d]
            lo, hi = s["minusGoldCi95"]
            out.append(
                f"| {c['slug']} | {d} | {s['faithful']}/{s['n']} ({s['faithfulRate']:.3f}) | "
                f"{s['minusGold']:+.3f} ({lo:+.3f}, {hi:+.3f}) | {s['rougeL']:.3f} | "
                f"{s['longerThanDialogue']} | {s['failedOrBlank']} | {c['outcome']} |"
            )
    out.append("")
    out.append(f"Metric valid (gold minus shuffled >= {VALIDITY_GAP} on both): {result['metricValid']}.")
    out.append(f"Winner (smallest qualifying candidate): {result['winner']}.")
    return "\n".join(out) + "\n"


if __name__ == "__main__":
    if len(sys.argv) not in (3, 5):
        sys.exit(__doc__)
    main(sys.argv[1:])
