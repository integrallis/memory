"""Recompute #25's frozen decision from complete observations and independent labels."""
import json
from pathlib import Path
import re

OUTCOMES = ("CONFIRMED", "REFUTED", "UNRESOLVABLE")
ARMS = ("original", "patched", "unavailable")
DATASET = dict(repository="princeton-nlp/SWE-bench_Verified",
               revision="c104f840cc67f8b6eec6f759ebc8b2693d585d4a",
               path="data/test-00000-of-00001.parquet",
               sha256="a45b1fe4e2f0c8390b2b2938ac83e92ed5979000856808f3679c07812e9e6dcd")


def require(condition, explanation):
    if not condition:
        raise ValueError("VOID: " + explanation)


def digest(value, length=64):
    return isinstance(value, str) and re.fullmatch("[0-9a-f]{" + str(length) + "}", value)


def by_id(rows, key, count):
    require(isinstance(rows, list) and len(rows) == count, f"expected {count} {key} rows")
    result = {r[key]: r for r in rows}
    require(len(result) == count, f"duplicate {key}")
    return result


def derive(raw, labels, host):
    require(raw["schema"] == "memory-citation-validation-v1"
            and labels["schema"] == "memory-citation-labels-v1", "unknown schema")
    require(raw["validator"] == "file-citation", "wrong validator")
    require(raw["dataset"] == labels["dataset"] == DATASET, "dataset pin mismatch")
    require(digest(raw["corpusSha256"]) and raw["corpusSha256"] == labels["corpusSha256"],
            "corpus hash mismatch")
    require(digest(raw["sourceCommit"], 40) and raw["sourceCommit"] == host["sourceCommit"],
            "source commit missing or mismatched")
    require(all(raw["runtime"].get(k) for k in ("javaVersion", "architecture", "vm", "os", "vmVersion")),
            "missing runtime identity")
    require(raw["runtime"]["architecture"] == host["machine"]
            and raw["runtime"]["javaVersion"] in host["java"], "runtime identity mismatch")
    selected = by_id(labels["selections"], "instanceId", 30)
    expected = by_id(labels["cases"], "id", 90)
    observed = by_id(raw["cases"], "id", 90)
    required_ids = {f"{iid}:{arm}" for iid in selected for arm in ARMS}
    require(set(expected) == set(observed) == required_ids, "missing or extra case ids")
    confusion = {a: {b: 0 for b in OUTCOMES} for a in OUTCOMES}
    arm_counts = {arm: {label: 0 for label in OUTCOMES} for arm in ARMS}
    arm_correct = {arm: 0 for arm in ARMS}
    for iid, source in selected.items():
        require(digest(source["baseCommit"], 40)
                and all(digest(source[k]) for k in ("originalSha256", "patchedSha256",
                                                     "citationSha256", "patchSha256")),
                "invalid source identity")
        require(source["patchedLabel"] in OUTCOMES and type(source["line"]) is int
                and source["line"] > 0, "invalid prepared label or location")
        for arm in ARMS:
            case_id = f"{iid}:{arm}"
            label = ("CONFIRMED" if arm == "original" else
                     "UNRESOLVABLE" if arm == "unavailable" else source["patchedLabel"])
            prepared = dict(id=case_id, arm=arm, instanceId=iid, repository=source["repository"],
                            baseCommit=source["baseCommit"], path=f"{arm}/{iid}/{source['path']}",
                            line=source["line"], expected=label,
                            sourceSha256=None if arm == "unavailable" else source[arm + "Sha256"],
                            citationSha256=source["citationSha256"])
            require(expected[case_id] == prepared, "prepared case disagrees with source selection")
            observation = observed[case_id]
            require({k: v for k, v in observation.items() if k != "observed"} == prepared,
                    "observation disagrees with independent label or hash")
            prediction = observation["observed"]
            require(prediction in OUTCOMES, "unknown observed outcome")
            confusion[label][prediction] += 1
            arm_counts[arm][label] += 1
            arm_correct[arm] += int(label == prediction)
    rows = [dict(outcome=o, population=sum(confusion[o].values()), correct=confusion[o][o])
            for o in OUTCOMES]
    require(all(r["population"] >= 10 for r in rows), "missing required outcome population")
    published_refutations = arm_counts["patched"]["REFUTED"]
    require(published_refutations > 0, "no refutation from a published patch")
    mismatches = sum(r["population"] - r["correct"] for r in rows)
    hits = confusion["CONFIRMED"]["CONFIRMED"] + confusion["REFUTED"]["REFUTED"]
    require(confusion == raw["confusion"] and mismatches == raw["mismatches"]
            and hits == raw["resolvableHits"], "reported counters disagree with individual observations")
    return dict(verdict="PASS" if mismatches == 0 else "FAIL", rows=rows, confusion=confusion,
                mismatches=mismatches, resolvableHits=hits, publishedRefutations=published_refutations,
                arms=[dict(arm=a, population=sum(arm_counts[a].values()), correct=arm_correct[a],
                           outcomes=arm_counts[a]) for a in ARMS],
                sourceCommit=raw["sourceCommit"], corpusSha256=raw["corpusSha256"],
                runtime=raw["runtime"], host=host)


def render(result):
    lines = ["# Citation validation result", "", f"Frozen decision: **{result['verdict']}**.", "",
             "Hit rate is correct predictions / cases bearing that independent label.", "",
             "| Expected outcome | Cases | Correct | Hit rate |",
             "|---|---:|---:|---:|"]
    for row in result["rows"]:
        lines.append(f"| {row['outcome']} | {row['population']} | {row['correct']} | "
                     f"{row['correct'] / row['population']:.2%} |")
    lines += ["", "Confusion matrix (rows expected, columns observed):", "",
              "| Expected | CONFIRMED | REFUTED | UNRESOLVABLE |", "|---|---:|---:|---:|"]
    for outcome in OUTCOMES:
        lines.append("| " + outcome + " | " + " | ".join(
            str(result["confusion"][outcome][p]) for p in OUTCOMES) + " |")
    lines += ["", "Published source states and synthetic availability controls:", "",
              "| Arm | Cases | Correct | Confirmed labels | Refuted labels | Unresolvable labels |",
              "|---|---:|---:|---:|---:|---:|"]
    for arm in result["arms"]:
        lines.append(f"| {arm['arm']} | {arm['population']} | {arm['correct']} | "
                     + " | ".join(str(arm["outcomes"][o]) for o in OUTCOMES) + " |")
    lines += ["", f"Resolvable hits: **{result['resolvableHits']}**. "
              f"Outcome mismatches: **{result['mismatches']}**. "
              f"Published-patch refutations: **{result['publishedRefutations']}**.", "",
              f"Evaluated source: `{result['sourceCommit']}`.",
              f"Corpus SHA-256: `{result['corpusSha256']}`.",
              f"JVM: {result['runtime']['vm']} {result['runtime']['vmVersion']}; "
              f"{result['host']['os']}; {result['host']['cpu']}; "
              f"{result['host']['memoryBytes']} bytes RAM.", "",
              "This finite corpus tests positional, literal citation validation only. Labels are",
              "constructed from pinned SWE-bench Verified code states, not native dataset labels.",
              "The unavailable arm is deliberately synthetic. No semantic truth, task-solving",
              "accuracy, retrieval quality, production success rate or timing claim follows.", ""]
    return "\n".join(lines)


def main():
    root = Path(__file__).resolve().parent
    try:
        documents = [json.loads((root / "raw" / name).read_text())
                     for name in ("observations.json", "labels.json", "host.json")]
        result = derive(*documents)
    except (KeyError, TypeError, ValueError, OSError) as error:
        raise SystemExit(f"VOID: incomplete or inconsistent evidence: {error}") from error
    (root / "results.md").write_text(render(result))


if __name__ == "__main__":
    main()
