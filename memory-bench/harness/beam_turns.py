"""BEAM (100K split) as a turn haystack for DatasetSweep's `beam-turns` dataset (#842).

    python3 memory-bench/harness/beam_turns.py <100K parquet> <out.jsonl>

Needs pyarrow. The parquet is `Mohammadta/BEAM` @ 3205395e897e7318c7b094ef4e6047b9b82dbb03,
`data/100K-00000-of-00001.parquet` (CC BY-SA 4.0), the revision W1.11 pinned in
beam_protocol.json. BEAM's text stays outside this repository; only the derived file's sha256 is
recorded.

One line per conversation, in the shape LocomoTurns reads (memory-bench/harness/derivative_keys.py):

- a turn is one message, id `m<message id>` (BEAM's per-conversation `id`), text `role: content`
  (run_beam.py's `turn` unit); empty messages are dropped and counted;
- a turn is dated by its session's time anchor carried forward within the session (run_beam.py's
  `turns_of`), plus its index in the session in seconds, so order inside a session is kept; a
  session whose first anchored message is not its first message carries that anchor back to the
  session start, counted;
- a question's gold is every message id in its `source_chat_ids` (a list, or a dict of lists such
  as knowledge_update's `original_info` / `updated_info`, nested lists flattened), as `m<id>`; ids naming no kept message
  are counted and dropped; abstention questions (no evidence) and questions left with no gold are
  skipped and counted;
- every question is asked one day after the conversation's last anchor (LoCoMo's convention in
  derivative_keys.py).

Prints the input and output sha256 and every count, so the record can check them.
"""
import ast
import hashlib
import json
import sys
from datetime import datetime, timedelta, timezone


def sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def parse_anchor(text):
    """run_beam.parse_anchor: 'March-15-2024' as the data writes it; None when absent."""
    if not text:
        return None
    for fmt in ("%B-%d-%Y", "%b-%d-%Y", "%Y-%m-%d"):
        try:
            return datetime.strptime(text, fmt).replace(tzinfo=timezone.utc)
        except ValueError:
            continue
    return None


def iso(when):
    return when.strftime("%Y-%m-%dT%H:%M:%SZ")


def literal(value):
    return ast.literal_eval(value) if isinstance(value, str) else value


def gold_ids(source):
    """Every id in source_chat_ids, flattened: a list, a dict of lists (keys in sorted order), or
    lists nested in either."""
    source = literal(source)
    out = []

    def walk(value):
        if value is None:
            return
        if isinstance(value, dict):
            for key in sorted(value):
                walk(value[key])
        elif isinstance(value, (list, tuple)):
            for item in value:
                walk(item)
        else:
            out.append(value)

    walk(source)
    return out


def convert(rows, counts):
    haystacks = []
    for row in rows:
        cid = str(row["conversation_id"])
        turns, last = [], None
        for s, session in enumerate(row["chat"]):
            anchors = [parse_anchor(m.get("time_anchor")) for m in session]
            first = next((a for a in anchors if a), None)
            if first is None:
                counts["sessions_without_anchor"] += 1
            elif anchors[0] is None:
                counts["sessions_anchor_carried_back"] += 1
            when = first if first is not None else last
            for i, m in enumerate(session):
                when = anchors[i] or when
                content = (m.get("content") or "").strip()
                if not content:
                    counts["empty_messages_dropped"] += 1
                    continue
                if when is None:
                    counts["messages_without_time"] += 1
                    continue
                # Index seconds keep the order within a session, capped at 59 so a turn never takes
                # the next minute; turns past index 59 share the 59th second (672 turns in 39
                # groups on the 100K split tie this way, noted in the #842 record).
                turns.append({"id": "m%d" % m["id"], "text": "%s: %s" % (m["role"], m["content"]),
                              "time": iso(when + timedelta(seconds=min(59, i)))})
                last = when if last is None or when > last else last
        known = {t["id"] for t in turns}
        counts["turns"] += len(turns)
        asked = iso(last + timedelta(days=1))
        queries = []
        for qtype, questions in sorted(literal(row["probing_questions"]).items()):
            for j, q in enumerate(questions):
                counts["questions"] += 1
                if qtype == "abstention":
                    counts["abstention_skipped"] += 1
                    continue
                ids = []
                for raw in gold_ids(q.get("source_chat_ids")):
                    try:
                        tid = "m%d" % int(raw)
                    except (TypeError, ValueError):
                        counts["unresolved_gold_ids"] += 1
                        continue
                    if tid in known:
                        if tid not in ids:
                            ids.append(tid)
                    else:
                        counts["unresolved_gold_ids"] += 1
                if not ids:
                    counts["without_resolvable_gold"] += 1
                    continue
                queries.append({"id": "%s/%s/%d" % (cid, qtype, j), "text": q["question"],
                                "category": qtype, "gold": ids, "askedAt": asked})
        counts["scored"] += len(queries)
        haystacks.append({"dataset": "beam", "id": cid, "turns": turns, "queries": queries})
    return haystacks


def main():
    if len(sys.argv) != 3:
        print(__doc__)
        sys.exit(2)
    import pyarrow.parquet as pq
    source, out = sys.argv[1], sys.argv[2]
    counts = {k: 0 for k in ("turns", "questions", "scored", "abstention_skipped",
                             "without_resolvable_gold", "unresolved_gold_ids", "empty_messages_dropped",
                             "messages_without_time", "sessions_without_anchor",
                             "sessions_anchor_carried_back")}
    rows = pq.read_table(source).to_pylist()
    haystacks = convert(rows, counts)
    with open(out, "w", encoding="utf-8") as f:
        for h in haystacks:
            f.write(json.dumps(h, ensure_ascii=False, sort_keys=True) + "\n")
    print("input sha256 %s" % sha256(source))
    print("conversations %d" % len(haystacks))
    for k in sorted(counts):
        print("%s %d" % (k, counts[k]))
    print("wrote %s sha256 %s" % (out, sha256(out)))


if __name__ == "__main__":
    main()
