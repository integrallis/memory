"""Prepare pinned published conversations; no retrieval or model calls."""
import argparse
import hashlib
import json
import re
from pathlib import Path

PINS = {
    "locomo10": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4",
    "longmemeval-s": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
}
STOP = set("a an and are as at be been being by can could did do does for from had has have how i in is it its me my of on or our should that the their them then there these they this those to was we were what when where which who why will with would you your".split())


def digest(text):
    return hashlib.sha256(text.encode()).hexdigest()


def keywords(question):
    words = list(dict.fromkeys(re.findall(r"[a-z0-9]+", question.lower())))
    useful = [w for w in words if w not in STOP and len(w) > 1]
    result = (useful or words)[:20]
    if not result or any(len(w) > 200 for w in result):
        raise ValueError("question cannot be represented by bounded keywords")
    return result


def query(qid, question, gold, category):
    return {"id": qid, "questionSha256": digest(question), "keywords": keywords(question),
            "gold": sorted(set(gold)), "category": str(category)}


def locomo(data):
    corpora, excluded = [], []
    for row in data:
        cid = "locomo10/" + row["sample_id"]
        events, queries = [], []
        sessions = sorted((k for k, v in row["conversation"].items()
                           if k.startswith("session_") and isinstance(v, list)),
                          key=lambda k: int(k.split("_")[1]))
        for session in sessions:
            for turn in row["conversation"][session]:
                events.append({"id": cid + "/" + turn["dia_id"], "source": turn["dia_id"],
                               "role": "user", "text": turn["speaker"] + ": " + turn["text"]})
        known = {e["source"] for e in events}
        if len(known) != len(events):
            raise ValueError("duplicate source turn ID: " + cid)
        for i, qa in enumerate(row["qa"]):
            qid = cid + "/qa/" + str(i)
            refs = qa.get("evidence", [])
            reason = None
            if qa["category"] == 5:
                reason = "adversarial category"
            elif not refs:
                reason = "empty evidence"
            elif any(not re.fullmatch(r"D\d+:\d+", x) for x in refs):
                reason = "noncanonical evidence ID"
            elif any(x not in known for x in refs):
                reason = "missing evidence target"
            if reason:
                excluded.append({"id": qid, "reason": reason, "sourceEvidence": refs})
            else:
                queries.append(query(qid, qa["question"], [cid + "/" + x for x in refs], qa["category"]))
        corpora.append({"dataset": "locomo10", "id": cid, "events": events, "queries": queries})
    return corpora, excluded


def longmemeval(data):
    selected = sorted(data, key=lambda q: digest(q["question_id"]))[:50]
    if len({q["question_id"] for q in data}) != len(data):
        raise ValueError("duplicate question ID")
    corpora, excluded = [], []
    for row in selected:
        cid = "longmemeval-s/" + row["question_id"]
        events, gold = [], []
        for si, session in enumerate(row["haystack_sessions"]):
            for ti, turn in enumerate(session):
                eid = cid + "/" + str(si) + "/" + str(ti)
                if turn["role"] not in ("user", "assistant"):
                    raise ValueError("unsupported source role")
                events.append({"id": eid, "source": row["haystack_session_ids"][si] + "/" + str(ti),
                               "role": turn["role"], "text": turn["content"]})
                if turn.get("has_answer") is True:
                    gold.append(eid)
        queries = []
        if gold:
            queries.append(query(cid, row["question"], gold, row["question_type"]))
        else:
            excluded.append({"id": cid, "reason": "no annotated answer turn"})
        corpora.append({"dataset": "longmemeval-s", "id": cid, "events": events, "queries": queries})
    return corpora, excluded


def manifest_of(payload):
    corpora = []
    for c in payload["corpora"]:
        events = [{"id": e["id"], "source": e["source"], "role": e["role"],
                   "textSha256": digest(e["text"])} for e in c["events"]]
        corpora.append({"dataset": c["dataset"], "id": c["id"], "events": events, "queries": c["queries"]})
    return {"pins": payload["pins"], "corpora": corpora, "excluded": payload["excluded"]}


def prepare(locomo_path, lme_path, out, spec):
    corpora, excluded = [], []
    for dataset, path, convert in [("locomo10", locomo_path, locomo),
                                   ("longmemeval-s", lme_path, longmemeval)]:
        raw = Path(path).read_bytes()
        if hashlib.sha256(raw).hexdigest() != PINS[dataset]:
            raise ValueError("dataset pin mismatch: " + dataset)
        cs, es = convert(json.loads(raw))
        corpora.extend(cs); excluded.extend(es)
    payload = {"schema": "memory-conversation-search-v1", "pins": PINS,
               "corpora": corpora, "excluded": excluded}
    serialized = json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n"
    Path(out).write_text(serialized)
    metadata = {"pins": PINS, "inputSha256": digest(serialized),
                "manifestSha256": digest(json.dumps(manifest_of(payload), sort_keys=True, separators=(",", ":"))),
                "corpora": len(corpora), "events": sum(len(c["events"]) for c in corpora),
                "questions": sum(len(c["queries"]) for c in corpora), "excluded": len(excluded)}
    Path(spec).write_text(json.dumps(metadata, indent=2) + "\n")
    print(json.dumps(metadata))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--locomo", required=True)
    parser.add_argument("--longmemeval", required=True)
    parser.add_argument("--out", required=True)
    parser.add_argument("--spec", required=True)
    args = parser.parse_args()
    if Path(args.out).exists() or Path(args.spec).exists():
        raise SystemExit("output already exists")
    prepare(args.locomo, args.longmemeval, args.out, args.spec)
