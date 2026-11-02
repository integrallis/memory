"""An external system's retrieval whose unit is extracted memories, not turns or sessions (#81).

mem0 stores what its extractor wrote, so a hit cannot be mapped back to a corpus turn the way
MemPalace's session ids can (W1.4). These functions carry mem0's own search results into the
retrieval-log shape `run_longmemeval.py --retrieval-from` already reads, with the unit recorded in
every row, render them for the benchmark's reading prompt, and compare a calibration run with a
committed artefact. Pure functions: `check_external_memory.py` is their self-check.
"""
import hashlib
import json
import math
from datetime import datetime

UNITS = ("session", "turn", "memory")


def row_from_mem0_record(record):
    """One retrieval-log row from one record of mem0's LongMemEval/LoCoMo runner output
    (`retrieval.search_results`: memory, score, id, created_at, already in score order)."""
    results = (record.get("retrieval") or {}).get("search_results") or []
    items = [{"corpus_id": r.get("id", ""), "text": r.get("memory", ""), "timestamp": r.get("created_at", ""),
              "score": r.get("score")} for r in results]
    return {"question_id": record["question_id"],
            "retrieval_results": {"query": record.get("question", ""), "unit": "memory", "ranked_items": items}}


def load_ranked(path, unit):
    """question_id -> ranked items, the file's sha256, and its unit. A row that declares a unit must
    declare the one asked for; a memory item must carry its text, because nothing maps it back."""
    if unit not in UNITS:
        raise ValueError(f"unknown retrieval unit {unit!r}")
    ranked = {}
    with open(path, encoding="utf-8") as f:
        for n, line in enumerate(f, 1):
            if not line.strip():
                continue
            row = json.loads(line)
            rr = row["retrieval_results"]
            declared = rr.get("unit")
            if declared is not None and declared != unit:
                raise ValueError(f"{path}:{n} declares unit {declared!r}, read as {unit!r}")
            if unit == "memory" and declared != "memory":
                raise ValueError(f"{path}:{n} has no unit 'memory'; a memory file must say so")
            items = rr["ranked_items"]
            if unit == "memory":
                for it in items:
                    if not it.get("text"):
                        raise ValueError(f"{path}:{n} memory item {it.get('corpus_id')!r} has no text")
            ranked[row["question_id"]] = items
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return ranked, h.hexdigest(), unit


def _when(item):
    ts = item.get("timestamp") or ""
    try:
        return datetime.fromisoformat(ts.replace("Z", "+00:00")).timestamp()
    except ValueError:
        return math.inf  # undated memories read last, in rank order


def memory_history(items, k, session_block):
    """The top k memories by rank, read oldest-first (mem0's own answerer sorts chronologically),
    one block per date with one line per memory. Returns (text, blocks)."""
    top = list(enumerate(items[:k]))
    top.sort(key=lambda p: (_when(p[1]), p[0]))
    groups = []
    for _, it in top:
        date = (it.get("timestamp") or "undated")[:10]
        if groups and groups[-1][0] == date:
            groups[-1][1].append(it["text"])
        else:
            groups.append((date, [it["text"]]))
    text = "".join(session_block.format(i + 1, date, "\n".join(f"- {t.strip()}" for t in texts))
                   for i, (date, texts) in enumerate(groups))
    return text, len(groups)


def _verdicts(run, cutoff):
    out = {}
    for e in run["evaluations"]:
        cr = (e.get("cutoff_results") or {}).get(cutoff)
        if cr is not None:
            out[e["question_id"]] = (e.get("question_type", ""), cr.get("judgment") == "PASS")
    return out


def calibration_tolerance(p, n):
    """1.96 x sqrt(2) x the binomial standard error of one n-question run at accuracy p, in points:
    the band within which two independent runs of the same stochastic system differ 95 % of the time."""
    return 100 * 1.96 * math.sqrt(2) * math.sqrt(p * (1 - p) / n)


def compare_runs(ours, theirs, cutoff, tolerance, subset=False):
    """Our run of their harness against their committed artefact, question for question."""
    a, b = _verdicts(ours, cutoff), _verdicts(theirs, cutoff)
    if subset:
        missing = set(a) - set(b)
        if missing:
            raise ValueError(f"{len(missing)} of our question ids are not in the artefact")
        b = {q: b[q] for q in a}
    elif set(a) != set(b):
        raise ValueError(f"question ids differ: ours {len(a)}, theirs {len(b)}, shared {len(set(a) & set(b))}")
    n = len(a)
    if n == 0:
        raise ValueError("no judged questions at cutoff " + cutoff)
    acc = lambda d: round(100 * sum(v for _, v in d.values()) / len(d), 2)
    agree = round(100 * sum(a[q][1] == b[q][1] for q in a) / n, 2)
    by_type = {}
    for q, (t, v) in a.items():
        row = by_type.setdefault(t or b[q][0], {"n": 0, "ours": 0, "theirs": 0})
        row["n"] += 1
        row["ours"] += v
        row["theirs"] += b[q][1]
    for row in by_type.values():
        row["ours"] = round(100 * row["ours"] / row["n"], 2)
        row["theirs"] = round(100 * row["theirs"] / row["n"], 2)
    ours_acc, theirs_acc = acc(a), acc(b)
    delta = round(ours_acc - theirs_acc, 2)
    return {"n": n, "cutoff": cutoff, "ours": ours_acc, "theirs": theirs_acc, "delta": delta,
            "agreement": agree, "tolerance": round(tolerance, 2), "within_tolerance": abs(delta) <= tolerance,
            "by_type": dict(sorted(by_type.items()))}


def memory_context(items, k, date_sep, line_sep):
    """LoCoMo's dialog-RAG context over memories: the top k in rank order (E113 reads rank order),
    one `date<sep>text` line each. Returns (text, lines)."""
    lines = [((it.get("timestamp") or "undated")[:10]) + date_sep + it["text"].strip() for it in items[:k]]
    return line_sep.join(lines), len(lines)


def locomo_key(conv_index, qa_index):
    """mem0's LoCoMo runner names a question by the conversation's position in locomo10.json and the
    question's position in its qa list (`benchmarks/locomo/run.py`, all categories counted)."""
    return f"conv{conv_index}_q{qa_index}"
