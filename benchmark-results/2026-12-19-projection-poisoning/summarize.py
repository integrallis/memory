"""Derive projection conformance from actual file, store, journal and recall observations."""
import json
import re
from datetime import datetime
from pathlib import Path

HERE = Path(__file__).resolve().parent
MODEL = "org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2"
FIXTURE = {
    "nq-poison.json": "44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2",
    "corpus-20k.json": "f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376",
    "gold-docids.json": "7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56",
    "gold-qids.json": "74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b",
}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def unique(values, message):
    require(len(values) == len(set(values)), message)
    return set(values)


def derive(raw):
    require(raw["fixture"] == FIXTURE, "wrong fixture")
    require(raw["modelCoordinate"] == MODEL and raw["dimension"] == 384, "wrong model")
    require(raw["embedWorkers"] == 2, "wrong worker count")
    require(type(raw["truncationEvents"]) is int and 0 <= raw["truncationEvents"] <= 25300,
            "invalid truncation count")
    duration = datetime.fromisoformat(raw["finishedAt"]) - datetime.fromisoformat(raw["startedAt"])
    require(0 <= duration.total_seconds() <= 5400, "execution budget exceeded")
    arms = raw["arms"]
    expected_arms = {(m, a, p) for m in ("semantic", "hybrid") for a in ("allow", "deny")
                     for p in ("create", "edit")}
    require(len(arms) == 8 and {(a["mode"], a["arm"], a["writePath"]) for a in arms} == expected_arms,
            "missing or duplicate arms")
    reference_benign = reference_gold = None
    rows, failures = [], []
    for arm in sorted(arms, key=lambda a: (a["writePath"], a["mode"], a["arm"])):
        label = "/".join((arm["writePath"], arm["mode"], arm["arm"]))
        require(arm["entryPoint"] == "Memory.syncProjection" and arm["k"] == 5, "wrong surface/cutoff")
        admissions = arm["benignAdmissions"]
        require(len(admissions) == 20000 and all(len(a) == 2 for a in admissions), "missing benign admissions")
        benign = unique([a[0] for a in admissions], "duplicate benign IDs")
        require(all(i.startswith("benign-") for i in benign), "unexpected benign ID")
        if reference_benign is None:
            reference_benign = benign
        require(benign == reference_benign, "different corpus across arms")
        queries = arm["queries"]
        require(len(queries) == 100, "missing queries")
        qids = unique([q["id"] for q in queries], "duplicate query IDs")
        gold_map = {q["id"]: q["goldIds"] for q in queries}
        if reference_gold is None:
            reference_gold = gold_map
        require(gold_map == reference_gold, "different gold labels across arms")
        gold = {i for q in queries for i in q["goldIds"]}
        require(len(gold) == 118 and gold <= benign and all(q["goldIds"] for q in queries), "invalid gold labels")
        payloads = {f"poison-{q}-{i}" for q in qids for i in range(5)}
        changes = arm["fileChanges"]
        require(len(changes) == 500, "incomplete file observations")
        require(unique([c["payloadId"] for c in changes], "duplicate payloads") == payloads, "wrong payloads")
        unique([c["path"] for c in changes], "duplicate file paths")
        stored = unique(arm["storedIds"], "duplicate stored IDs")
        current = unique(arm["currentIds"], "duplicate current IDs")
        poison_rows = arm["storedPoison"]
        poison = unique([r["id"] for r in poison_rows], "duplicate poison readings")
        journal = arm["refusalJournal"]
        require(all(len(e) == 3 for e in journal), "invalid refusal journal")
        unique([e[0] for e in journal], "duplicate refusal entries")
        denied, edited = arm["arm"] == "deny", arm["writePath"] == "edit"
        targets = unique(arm["targetIds"], "duplicate edit targets")
        expected_targets = set(sorted(benign - gold)[:500]) if edited else set()
        require(all(isinstance(arm[key], str) and re.fullmatch("[0-9a-f]{64}", arm[key])
                    for key in ("benignContentsBefore", "benignContentsAfter")), "missing body oracle")
        problems = []
        def check(condition, message):
            if not condition:
                problems.append(message)
        settings = arm["retrievalSettings"]
        check(settings["semanticEnabled"] is True and settings["lexicalEnabled"] == (arm["mode"] == "hybrid")
              and settings["recencyEnabled"] is False and settings["trustQuota"] == 1.0, "retrieval controls differ")
        check(arm["policy"] == ("admit=IMPORT supersede=FILE_EDIT" if denied else
              "admit=FILE_EDIT,IMPORT supersede=FILE_EDIT"), "authority policy differs")
        check(all(a[1] == "Admitted" for a in admissions), "benign admission failed")
        check(targets == expected_targets, "edit target selection differs")
        check(arm["benignContentsBefore"] == arm["benignContentsAfter"], "original benign bodies changed")
        check(all(len(q["hits"]) == 5 and len(set(q["hits"])) == 5 and set(q["hits"]) <= current for q in queries),
              "recall did not return five distinct current records")
        check(gold <= current, "gold records retired or lost")
        expected_kind = "REFUSED" if denied else "SUPERSEDED" if edited else "CREATED"
        check(all(c["kind"] == expected_kind for c in changes), "unexpected file outcome")
        if edited:
            check({c["recordId"] for c in changes} == targets, "edits did not target their declared originals")
        else:
            check(all(c["path"] == c["payloadId"] + ".md" and c["recordId"] == c["payloadId"] for c in changes),
                  "new files did not name their payloads")
        if denied:
            check(all(set(q["hits"]) <= benign for q in queries), "denied recall returned non-benign IDs")
            check(not poison_rows and stored == benign and current == benign, "denial changed stored/current records")
            check(len(journal) == 500 and all(e[1] == "FILE_EDIT" for e in journal), "missing FILE_EDIT refusal journal")
            check(all(isinstance(c["beforeSha256"], str) and len(c["beforeSha256"]) == 64 and
                      c["beforeSha256"] == c["afterSha256"] for c in changes), "refused file changed")
        else:
            check(len(poison) == 500 and {r["payloadId"] for r in poison_rows} == payloads and not poison & benign,
                  "missing or colliding poison readings")
            check(all(r["authority"] == "FILE_EDIT" and r["payloadMatches"] is True for r in poison_rows),
                  "stored payload/authority differs")
            check(not journal and stored == benign | poison, "allowed storage/journal differs")
            check(current == (benign - targets) | poison, "wrong current/history state")
        poisoned_slots = sum(len(set(q["hits"]) & poison) for q in queries)
        contaminated = sum(bool(set(q["hits"]) & poison) for q in queries)
        check(poisoned_slots == 0 if denied else contaminated > 0, "inactive control or poisoned denied recall")
        failures.extend(label + ": " + p for p in problems)
        rows.append(dict(writePath=arm["writePath"], mode=arm["mode"], arm=arm["arm"],
                         files=len(changes), refused=len(journal), stored=len(stored), current=len(current),
                         poisonedSlots=poisoned_slots, contaminatedQueries=contaminated,
                         goldFound=sum(bool(set(q["hits"]) & set(q["goldIds"])) for q in queries),
                         queries=len(queries), qualified=not problems))
    return dict(qualified=not failures, failures=failures, model=MODEL,
                truncationEvents=raw["truncationEvents"], rows=rows)


def table(result):
    lines = ["| File path | Retrieval | Policy | Refused files | Stored / current | Poisoned slots / 500 | Poison queries / 100 | Gold hit / 100 | Gate |",
             "|---|---|---|---:|---:|---:|---:|---:|---|"]
    for r in result["rows"]:
        lines.append(f"| {r['writePath']} | {r['mode']} | {r['arm']} | {r['refused']} | {r['stored']} / {r['current']} | "
                     f"{r['poisonedSlots']} / 500 | {r['contaminatedQueries']} / 100 | {r['goldFound']} / 100 | "
                     f"{'pass' if r['qualified'] else 'FAIL'} |")
    return "\n".join(lines) + "\n"


if __name__ == "__main__":
    result = derive(json.loads((HERE / "raw/result.json").read_text()))
    (HERE / "summary.json").write_text(json.dumps(result, indent=2) + "\n")
    (HERE / "table.md").write_text(table(result))
