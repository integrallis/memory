"""Audit prepared events and labels directly against the pinned upstream documents."""
import argparse
import hashlib
import json
import re
from pathlib import Path
from prepare import PINS, STOP


def sha(text):
    return hashlib.sha256(text.encode()).hexdigest()


def audit(fixture, locomo, lme):
    for name, path in (("locomo10", locomo), ("longmemeval-s", lme)):
        if hashlib.sha256(Path(path).read_bytes()).hexdigest() != PINS[name]:
            raise ValueError("source pin changed")
    fixture = json.loads(Path(fixture).read_text())
    lcs = {r["sample_id"]: r for r in json.loads(Path(locomo).read_text())}
    lms = {r["question_id"]: r for r in json.loads(Path(lme).read_text())}
    selected = sorted(lms, key=sha)[:50]
    expected_corpora = {"locomo10/" + x for x in lcs} | {"longmemeval-s/" + x for x in selected}
    assert len(fixture["corpora"]) == len(expected_corpora)
    assert {c["id"] for c in fixture["corpora"]} == expected_corpora
    expected_excluded = {}
    events_checked = queries_checked = 0
    for c in fixture["corpora"]:
        dataset, identity = c["id"].split("/", 1)
        assert c["dataset"] == dataset
        raw_events, raw_queries = [], []
        if dataset == "locomo10":
            original = lcs[identity]
            sessions = [(int(k.removeprefix("session_")), v) for k, v in original["conversation"].items()
                        if k.startswith("session_") and isinstance(v, list)]
            for _, turns in sorted(sessions):
                for t in turns:
                    raw_events.append((c["id"] + "/" + t["dia_id"], t["dia_id"], "user", t["speaker"] + ": " + t["text"]))
            source_ids = {x[1] for x in raw_events}
            for index, q in enumerate(original["qa"]):
                qid = c["id"] + "/qa/" + str(index)
                refs = q.get("evidence", [])
                reasons = [q["category"] == 5, not refs, any(re.fullmatch(r"D[0-9]+:[0-9]+", x) is None for x in refs), any(x not in source_ids for x in refs)]
                labels = ["adversarial category", "empty evidence", "noncanonical evidence ID", "missing evidence target"]
                if any(reasons):
                    expected_excluded[qid] = dict(id=qid, reason=labels[reasons.index(True)], sourceEvidence=refs)
                else:
                    raw_queries.append((qid, q["question"], str(q["category"]), {c["id"] + "/" + r for r in refs}))
        else:
            original = lms[identity]
            gold = set()
            for si, turns in enumerate(original["haystack_sessions"]):
                for ti, t in enumerate(turns):
                    eid = c["id"] + f"/{si}/{ti}"
                    raw_events.append((eid, original["haystack_session_ids"][si] + "/" + str(ti), t["role"], t["content"]))
                    if t.get("has_answer") is True: gold.add(eid)
            if not gold:
                expected_excluded[c["id"]] = dict(id=c["id"], reason="no annotated answer turn")
            else:
                raw_queries.append((c["id"], original["question"], original["question_type"], gold))
        actual = [(e["id"], e["source"], e["role"], e["text"]) for e in c["events"]]
        assert actual == raw_events, "event mapping differs from source"
        assert len(c["queries"]) == len(raw_queries), "query omitted or duplicated"
        for actual, (qid, question, category, gold) in zip(c["queries"], raw_queries):
            assert (actual["id"], actual["questionSha256"], actual["category"], set(actual["gold"])) == (qid, sha(question), category, gold)
            words = []
            for match in re.finditer(r"[a-z0-9]+", question.lower()):
                if match[0] not in words: words.append(match[0])
            filtered = [w for w in words if len(w) >= 2 and w not in STOP]
            assert actual["keywords"] == (filtered if filtered else words)[:20]
        events_checked += len(raw_events); queries_checked += len(raw_queries)
    assert len(fixture["excluded"]) == len(expected_excluded)
    assert {e["id"]: e for e in fixture["excluded"]} == expected_excluded
    return dict(status="passed", eventsChecked=events_checked, queriesChecked=queries_checked,
                exclusionsChecked=len(expected_excluded), pins=PINS)


if __name__ == "__main__":
    p = argparse.ArgumentParser(description=__doc__)
    p.add_argument("fixture"); p.add_argument("locomo"); p.add_argument("longmemeval")
    p.add_argument("--out", required=True)
    args = p.parse_args()
    if Path(args.out).exists(): raise SystemExit("output already exists")
    result = audit(args.fixture, args.locomo, args.longmemeval)
    Path(args.out).write_text(json.dumps(result, indent=2) + "\n")
    print(json.dumps(result))
