#!/usr/bin/env python3
"""Exports MemoryAgentBench's LongMemEval contexts as turns with published gold, for C12 (#278).

MemoryAgentBench's Accurate_Retrieval split holds five contexts whose source is `longmemeval_s*`.
Each context is a list of (chat time, session) pairs and is asked sixty questions. Its metadata
keeps, per question, the LongMemEval sessions behind it with LongMemEval's own per-turn
`has_answer` labels. This export lays each context out as turns in the context's own order and gives
each question the ids of its `has_answer` turns, found by matching each of the question's metadata
sessions to the context session with the same (role, content) sequence. Nobody here labels
anything: the gold is LongMemEval's, carried by MemoryAgentBench.

No model, no network beyond the dataset fetch (served from the local cache when present). The
context is parsed with ast.literal_eval, which evaluates literals only.

Protocol: benchmark-results/2026-12-05-c12-mab-collateral/README.md.

Usage: export_mab_lme_turns.py <out.json>
Self-check (no dataset, no network): check_export_mab_lme_turns.py
"""
import ast
import hashlib
import json
import sys

DATASET = "ai-hyz/MemoryAgentBench"
# The revision run_memory_bench.py pins (DATASET_REVISION); repeated here, as export_cr_claims.py
# does, so this script does not import the whole runner.
REVISION = "7ea066982b140a19337e17e60d45d4076e042faf"
SPLIT = "Accurate_Retrieval"
SOURCE = "longmemeval_s*"


def signature(session):
    return tuple((t["role"], t["content"]) for t in session)


def export(samples):
    contexts = []
    totals = dict(contexts=0, sessions=0, turns=0, questions=0, questionsWithoutGold=0,
                  metadataSessions=0, metadataSessionsUnmatched=0, goldTurns=0)
    for index, sample in enumerate(samples):
        meta = sample["metadata"] or {}
        if meta.get("source") != SOURCE:
            continue
        pairs = ast.literal_eval(sample["context"])
        if len(pairs) % 2:
            raise SystemExit(f"sample {index}: context is not (time, session) pairs")
        turns, where = [], {}
        for s in range(0, len(pairs), 2):
            stamp, session = pairs[s], pairs[s + 1]
            if not (isinstance(stamp, str) and stamp.startswith("Chat Time: ")):
                raise SystemExit(f"sample {index}: pair {s // 2} has no chat time")
            number = s // 2
            ids = []
            for t, turn in enumerate(session):
                tid = f"s{number}#{t}"
                ids.append(tid)
                turns.append({"id": tid, "role": turn["role"], "content": turn["content"],
                              "time": stamp[len("Chat Time: "):]})
            where.setdefault(signature(session), []).append(ids)
        questions = []
        unmatched = 0
        for q, question in enumerate(sample["questions"]):
            gold = []
            for session in meta["haystack_sessions"][q]:
                totals["metadataSessions"] += 1
                found = where.get(signature(session))
                if not found:
                    unmatched += 1
                    continue
                for ids in found:  # a session the context repeats: every copy carries the label
                    for t, turn in enumerate(session):
                        if turn.get("has_answer") and ids[t] not in gold:
                            gold.append(ids[t])
            answer = sample["answers"][q]
            answers = [str(a) for a in (answer if isinstance(answer, list) else [answer])]
            if not gold:
                totals["questionsWithoutGold"] += 1
            totals["goldTurns"] += len(gold)
            questions.append({
                "id": meta["question_ids"][q],
                "type": meta["question_types"][q],
                "date": meta["question_dates"][q],
                "question": question,
                "answer": answers[0],
                "answersDistinct": len(set(answers)),
                "gold": gold,
            })
        totals["metadataSessionsUnmatched"] += unmatched
        totals["contexts"] += 1
        totals["sessions"] += len(pairs) // 2
        totals["turns"] += len(turns)
        totals["questions"] += len(questions)
        contexts.append({
            "id": f"ar{index}",
            "contextSha256": hashlib.sha256(sample["context"].encode("utf-8")).hexdigest(),
            "metadataSessionsUnmatched": unmatched,
            "turns": turns,
            "questions": questions,
        })
    return {"dataset": DATASET, "revision": REVISION, "split": SPLIT, "source": SOURCE,
            "totals": totals, "contexts": contexts}


def main():
    from datasets import load_dataset  # here, so check_export_mab_lme_turns.py needs no install

    out = sys.argv[1]
    document = export(load_dataset(DATASET, split=SPLIT, revision=REVISION))
    payload = json.dumps(document, ensure_ascii=False, indent=1) + "\n"
    with open(out, "w", encoding="utf-8") as f:
        f.write(payload)
    print("dataset", DATASET, "revision", REVISION, "split", SPLIT, "source", SOURCE)
    print("totals", json.dumps(document["totals"], sort_keys=True))
    print("sha256", hashlib.sha256(payload.encode("utf-8")).hexdigest())


if __name__ == "__main__":
    main()
