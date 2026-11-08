"""C3 / C5 (#281, #266): published datasets rewritten as haystacks of raw units plus derivatives.

The Java sweep (`DerivativeKeySweep`, `:memory-bench:runDerivativeKeys`) reads one JSON object per
line. Each haystack carries its raw units ("turns"), one or more families of derivatives that cite
the raw units they were written from, and the queries asked of it with their gold raw-unit ids and
answer strings. No model is called here: every derivative is published with the dataset (LoCoMo's
`observation` and `session_summary`, LongMemEval's released turn-userfact key expansions) or parsed
exactly (MemoryAgentBench's numbered statements, `ground_truth.statements`).

    derivative_keys.py locomo        <locomo10.json> <out.jsonl>
    derivative_keys.py longmemeval-s <longmemeval_s_cleaned.json> <turn-userfact.json> <out.jsonl> [limit]
    derivative_keys.py mab-cr        <out.jsonl> [max_context_tokens]

The output stays outside the repository: LoCoMo is CC BY-NC 4.0, and none of these files is ours to
redistribute. Every run prints the input and output sha256 and the counts the README checks.
"""
import hashlib
import json
import re
import sys
from datetime import datetime, timedelta, timezone

EVIDENCE_SEPARATOR = re.compile(r"[;,\s]+")  # GoldSurvival.EVIDENCE_SEPARATOR, so E119's count holds


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for block in iter(lambda: f.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def iso(when):
    return None if when is None else when.strftime("%Y-%m-%dT%H:%M:%SZ")


def write(out, haystacks):
    with open(out, "w", encoding="utf-8") as f:
        for h in haystacks:
            f.write(json.dumps(h, ensure_ascii=False, sort_keys=True) + "\n")
    print(f"wrote {out} sha256 {sha256(out)}")


# --- LoCoMo-10 -----------------------------------------------------------------------------------

def locomo_date(text):
    # run_locomo.parse_date and GoldSurvival.LOCOMO_STAMP: '%I:%M %p on %d %B, %Y', UTC.
    return datetime.strptime(text.strip(), "%I:%M %p on %d %B, %Y").replace(tzinfo=timezone.utc)


def locomo_turn_text(turn):
    # run_locomo.turn_text: E113's memory unit, LoCoMo's 'dialog' RAG database form.
    text = turn["speaker"] + ' said, "' + turn["text"] + '"'
    if turn.get("blip_caption"):
        text += " and shared " + turn["blip_caption"]
    return text


def resolve(raw, known, unresolved, where):
    ids = []
    for entry in raw if isinstance(raw, list) else [raw]:
        for token in EVIDENCE_SEPARATOR.split(str(entry).strip()):
            if not token:
                continue
            if token in known:
                if token not in ids:
                    ids.append(token)
            else:
                unresolved.append(f"{where}/{token}")
    return ids


def locomo(path, out):
    data = json.load(open(path, encoding="utf-8"))
    haystacks, counts = [], dict(turns=0, questions=0, scored=0, excluded_category5=0,
                                 without_resolvable_evidence=0, gold_turn_union=0, observations=0,
                                 observations_without_source=0, summaries=0)
    unresolved_evidence, unresolved_obs = [], []
    for sample in data:
        sid = sample["sample_id"]
        conv = sample["conversation"]
        sessions = sorted((int(k.split("_")[1]) for k in conv if re.fullmatch(r"session_\d+", k)))
        turns, session_turns, session_time, last = [], {}, {}, None
        for n in sessions:
            when = locomo_date(conv[f"session_{n}_date_time"])
            session_time[n] = when
            last = when if last is None or when > last else last
            session_turns[n] = []
            for t, turn in enumerate(conv[f"session_{n}"]):
                # E113's occurredAt: the session's date_time plus the turn index in seconds.
                turns.append({"id": turn["dia_id"], "text": locomo_turn_text(turn),
                              "time": iso(when.replace(second=min(59, t)))})
                session_turns[n].append(turn["dia_id"])
        known = {t["id"] for t in turns}
        counts["turns"] += len(turns)

        observations = []
        for key, by_speaker in sample["observation"].items():
            n = int(key.split("_")[1])
            for speaker, entries in by_speaker.items():
                for j, (text, source) in enumerate(entries):
                    counts["observations"] += 1
                    sources = resolve(source, known, unresolved_obs, f"{sid}/{key}/{speaker}/{j}")
                    if not sources:
                        counts["observations_without_source"] += 1
                    observations.append({"id": f"obs:{n}:{speaker}:{j}", "text": text,
                                         "sources": sources, "time": iso(session_time[n])})
        summaries = []
        for key, text in sample["session_summary"].items():
            n = int(key.split("_")[1])
            counts["summaries"] += 1
            # A session summary is written from its whole session, so it cites every turn in it.
            summaries.append({"id": f"sum:{n}", "text": text, "sources": list(session_turns[n]),
                              "time": iso(session_time[n])})

        queries, gold_union = [], set()
        asked = last + timedelta(days=1)
        for i, qa in enumerate(sample["qa"]):
            counts["questions"] += 1
            category = qa["category"]
            evidence = resolve(qa.get("evidence", []), known, unresolved_evidence, f"{sid}/qa{i}")
            gold_union |= set(evidence)
            if category == 5:
                # Adversarial: no answer to contain, and E113's judged protocol skips it too.
                counts["excluded_category5"] += 1
                continue
            if not evidence:
                counts["without_resolvable_evidence"] += 1
                continue
            answer = str(qa["answer"])
            if category == 3:
                answer = answer.split(";")[0].strip()  # LoCoMo evaluation.py: gold before ';'
            queries.append({"id": f"{sid}/qa{i}", "text": qa["question"], "category": str(category),
                            "gold": evidence, "answers": [answer], "askedAt": iso(asked)})
        counts["scored"] += len(queries)
        counts["gold_turn_union"] += len(gold_union)
        haystacks.append({"dataset": "locomo", "id": sid, "turns": turns,
                          "derivatives": {"observation": observations, "summary": summaries},
                          "queries": queries})
    print(f"input {path} sha256 {sha256(path)}")
    print("counts " + json.dumps(counts, sort_keys=True))
    print(f"unresolved evidence ids {len(unresolved_evidence)}: {unresolved_evidence}")
    print(f"unresolved observation source ids {len(unresolved_obs)}: {unresolved_obs}")
    write(out, haystacks)


# --- LongMemEval-S --------------------------------------------------------------------------------

def lme_date(text):
    # LongMemEvalEvalSet.STAMP: 'yyyy/MM/dd (EEE) HH:mm', UTC; unparseable -> untimed.
    try:
        return datetime.strptime(text.strip(), "%Y/%m/%d (%a) %H:%M").replace(tzinfo=timezone.utc)
    except (ValueError, AttributeError):
        return None


def lme_facts(cache, session_id, turn_index):
    # LongMemEval index_expansion_utils.fetch_expansion_from_cache, key = session + '_' + (turn + 1).
    value = cache.get(f"{session_id}_{turn_index + 1}".replace("answer_", "").replace("noans_", ""))
    if value is None:
        return [], False
    if isinstance(value, str):
        value = [value]
    if not isinstance(value, list):
        return [], True
    return [str(x) for x in value if str(x).strip()], False


def longmemeval(path, facts_path, out, limit=125):
    cache = json.load(open(facts_path, encoding="utf-8"))
    data = json.load(open(path, encoding="utf-8"))
    haystacks = []
    counts = dict(records_scanned=0, skipped_no_flagged_turn=0, scored=0, turns=0, user_turns=0,
                  user_turns_with_facts=0, facts=0, malformed_fact_entries=0, gold_turns=0,
                  gold_user_turns_with_facts=0, repeated_turn_ids=0)
    # LongMemEvalEvalSet.load(file, 0, limit, null): the limit bounds records scanned.
    for question in data[:limit]:
        counts["records_scanned"] += 1
        # Ordered maps keyed by id, as LongMemEvalEvalSet's LinkedHashMap: a session id repeated in
        # one haystack (4 of questions 0-124) keeps its first position and takes the later text and
        # time, and its gold flags are unioned. That is what #184's rows were measured on.
        turns, facts, gold = {}, {}, {}
        for session_id, date, session in zip(question["haystack_session_ids"],
                                             question["haystack_dates"], question["haystack_sessions"]):
            when = lme_date(date)
            for t, turn in enumerate(session):
                tid = f"{session_id}#{t}"
                if tid in turns:
                    counts["repeated_turn_ids"] += 1
                turns[tid] = {"id": tid, "text": turn["role"] + ": " + turn["content"], "time": iso(when)}
                if turn.get("has_answer"):
                    gold[tid] = True
                for stale in [k for k in facts if k.startswith(tid + "~")]:
                    del facts[stale]
                if turn["role"] != "user":
                    continue  # LongMemEval expands user turns only (run_retrieval.py:261-266)
                counts["user_turns"] += 1
                found, malformed = lme_facts(cache, session_id, t)
                counts["malformed_fact_entries"] += malformed
                if found:
                    counts["user_turns_with_facts"] += 1
                    if turn.get("has_answer"):
                        counts["gold_user_turns_with_facts"] += 1
                for j, fact in enumerate(found):
                    facts[f"{tid}~f{j}"] = {"id": f"{tid}~f{j}", "text": fact, "sources": [tid], "time": iso(when)}
        turns, facts, gold = list(turns.values()), list(facts.values()), list(gold)
        if not gold:
            counts["skipped_no_flagged_turn"] += 1
            continue
        counts["scored"] += 1
        counts["turns"] += len(turns)
        counts["facts"] += len(facts)
        counts["gold_turns"] += len(gold)
        asked = lme_date(question.get("question_date", ""))
        haystacks.append({"dataset": "longmemeval-s", "id": question["question_id"], "turns": turns,
                          "derivatives": {"userfact": facts},
                          "queries": [{"id": question["question_id"], "text": question["question"],
                                       "category": question["question_type"], "gold": gold,
                                       "answers": [str(question["answer"])], "askedAt": iso(asked)}]})
    print(f"input {path} sha256 {sha256(path)}")
    print(f"input {facts_path} sha256 {sha256(facts_path)}")
    print("counts " + json.dumps(counts, sort_keys=True))
    write(out, haystacks)


# --- MemoryAgentBench Conflict_Resolution ---------------------------------------------------------

CHUNK_TOKENS = 128  # inside E51/E53's 64-256 knee; frozen in the README before the run


def mab(out, max_context_tokens=None):
    import tiktoken
    from datasets import load_dataset
    from ground_truth import statements

    encoding = tiktoken.get_encoding("o200k_base")
    split = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution",
                              revision="7ea066982b140a19337e17e60d45d4076e042faf"))
    haystacks, counts = [], dict(samples=0, skipped_samples=[], statements=0, chunks=0, questions=0)
    for index, sample in enumerate(split):
        meta = sample.get("metadata") or {}
        name = str(meta.get("source", f"sample{index}"))
        context_tokens = len(encoding.encode_ordinary(sample["context"]))
        if max_context_tokens and context_tokens > max_context_tokens:
            counts["skipped_samples"].append(f"{index}:{name}:{context_tokens}")
            continue
        found = statements(sample["context"])
        derivatives, turns, current, current_tokens = [], [], [], 0

        def flush():
            if current:
                cid = f"c{len(turns)}"
                turns.append({"id": cid, "text": " ".join(f"{p}. {s}" for p, s in current), "time": None})
                for p, s in current:
                    derivatives.append({"id": f"s{p}", "text": f"{p}. {s}", "sources": [cid], "time": None})

        for position, sentence in found:
            size = len(encoding.encode_ordinary(f"{position}. {sentence} "))
            if current and current_tokens + size > CHUNK_TOKENS:
                flush()
                current, current_tokens = [], 0
            current.append((position, sentence))
            current_tokens += size
        flush()
        queries = []
        for q, (question, answer) in enumerate(zip(sample["questions"], sample["answers"])):
            answers = [str(a) for a in (answer if isinstance(answer, list) else [answer])]
            queries.append({"id": f"{index}/q{q}", "text": question, "category": name, "gold": [],
                            "answers": answers, "askedAt": None})
        counts["samples"] += 1
        counts["statements"] += len(derivatives)
        counts["chunks"] += len(turns)
        counts["questions"] += len(queries)
        print(f"  sample {index} {name}: {context_tokens} context tokens, {len(found)} statements, "
              f"{len(turns)} chunks, {len(queries)} questions")
        haystacks.append({"dataset": "mab-cr", "id": f"{index}:{name}", "turns": turns,
                          "derivatives": {"statement": derivatives}, "queries": queries})
    print("dataset ai-hyz/MemoryAgentBench revision 7ea066982b140a19337e17e60d45d4076e042faf")
    print("counts " + json.dumps(counts, sort_keys=True))
    write(out, haystacks)


if __name__ == "__main__":
    kind = sys.argv[1]
    if kind == "locomo":
        locomo(sys.argv[2], sys.argv[3])
    elif kind == "longmemeval-s":
        longmemeval(sys.argv[2], sys.argv[3], sys.argv[4], int(sys.argv[5]) if len(sys.argv) > 5 else 125)
    elif kind == "mab-cr":
        mab(sys.argv[2], int(sys.argv[3]) if len(sys.argv) > 3 else None)
    else:
        raise SystemExit(__doc__)
