"""Self-check for external_memory.py (#81): an external retrieval whose unit is extracted memories.

Written before the module. Pure functions only; no network, no dataset. Exit 1 on any failure."""
import json
import os
import sys
import tempfile

import external_memory as em

failures = []


def check(cond, what):
    if not cond:
        failures.append(what)


# 1. a mem0 runner record converts to one retrieval-log row whose unit is "memory", rank order kept
record = {"question_id": "q1", "question": "What is my cat called?",
          "retrieval": {"search_results": [
              {"memory": "User's cat is named Luna.", "score": 0.9, "id": "m2", "created_at": "2026-04-05T10:00:00-07:00"},
              {"memory": "User adopted a cat in spring.", "score": 0.5, "id": "m1", "created_at": "2026-04-04T09:00:00-07:00"},
              {"memory": "User likes tea.", "score": 0.2, "id": "m3", "created_at": "2026-04-05T11:00:00-07:00"}]}}
row = em.row_from_mem0_record(record)
check(row["question_id"] == "q1", "question id carried")
check(row["retrieval_results"]["unit"] == "memory", "unit recorded in the row")
items = row["retrieval_results"]["ranked_items"]
check([i["corpus_id"] for i in items] == ["m2", "m1", "m3"], "rank order kept (score order)")
check(all(i["text"] and i["timestamp"] for i in items), "text and timestamp present on every item")

# 2. loading validates the unit: a memory file read as sessions is refused, and vice versa
with tempfile.TemporaryDirectory() as d:
    p = os.path.join(d, "r.jsonl")
    with open(p, "w") as f:
        f.write(json.dumps(row) + "\n")
    ranked, sha, unit = em.load_ranked(p, "memory")
    check(unit == "memory" and len(sha) == 64 and list(ranked) == ["q1"], "memory file loads as memory")
    try:
        em.load_ranked(p, "session")
        failures.append("a memory file must not load as unit=session")
    except ValueError:
        pass
    bad = dict(row, retrieval_results=dict(row["retrieval_results"], ranked_items=[{"corpus_id": "x"}]))
    with open(p, "w") as f:
        f.write(json.dumps(bad) + "\n")
    try:
        em.load_ranked(p, "memory")
        failures.append("a memory item without text must be refused")
    except ValueError:
        pass

# 3. history: the top k by rank, then read oldest-first (mem0's own reader sorts chronologically),
#    grouped one block per date; k cuts BEFORE the sort
block = "\n### Session {}:\nSession Date: {}\nSession Content:\n{}\n"
text, blocks = em.memory_history(items, 2, block)
check(blocks == 2, f"two dates among the top 2 -> two blocks, got {blocks}")
check(text.index("adopted") < text.index("Luna"), "oldest first within the cut")
check("tea" not in text, "k=2 cuts the third-ranked memory")
text3, blocks3 = em.memory_history(items, 3, block)
check(blocks3 == 2 and text3.index("Luna") < text3.index("tea"), "same-date memories keep their time order")
check(em.memory_history([], 5, block) == ("", 0), "no memories -> empty history")

# 3b. LoCoMo reads in rank order (E113's get_rag_context dialog mode), one `date: text` line per memory
ctx, n = em.memory_context(items, 2, ": ", "\n")
check(n == 2 and ctx.splitlines()[0].startswith("2026-04-05: User's cat"), f"rank order, date prefix; got {ctx!r}")
check("tea" not in ctx, "k cuts")
check(em.locomo_key(3, 17) == "conv3_q17", "their LoCoMo question id: conversation index and qa index")

# 4. the calibration compare: identical ids required; agreement and accuracy difference reported;
#    exit status by the frozen tolerance
def art(verdicts):
    return {"evaluations": [{"question_id": q, "question_type": t, "cutoff_results": {"top_200": {"judgment": v}}}
                            for q, t, v in verdicts] + [{"question_id": q, "question_type": t} for q, t, _ in verdicts]}

theirs = art([("a", "x", "PASS"), ("b", "x", "PASS"), ("c", "y", "FAIL"), ("d", "y", "PASS")])
ours = art([("a", "x", "PASS"), ("b", "x", "FAIL"), ("c", "y", "FAIL"), ("d", "y", "PASS")])
rep = em.compare_runs(ours, theirs, "top_200", tolerance=30.0)
check(rep["n"] == 4 and rep["agreement"] == 75.0, f"agreement 3/4, got {rep}")
check(rep["ours"] == 50.0 and rep["theirs"] == 75.0 and rep["delta"] == -25.0, "accuracies and delta")
check(rep["within_tolerance"] is True, "25 points is within a 30-point tolerance")
check(em.compare_runs(ours, theirs, "top_200", tolerance=3.6)["within_tolerance"] is False, "and outside 3.6")
check(rep["by_type"]["x"] == {"n": 2, "ours": 50.0, "theirs": 100.0}, f"per-type rows, got {rep['by_type']}")
try:
    em.compare_runs(art([("a", "x", "PASS")]), theirs, "top_200", tolerance=3.6)
    failures.append("different question ids must be refused")
except ValueError:
    pass
check(em.compare_runs(art([("a", "x", "PASS")]), theirs, "top_200", tolerance=3.6, subset=True)["n"] == 1,
      "subset mode compares on our ids only (the pilot)")

# 5. the frozen tolerance is derived, not typed
check(abs(em.calibration_tolerance(0.91, 500) - 3.55) < 0.01, f"tolerance 1.96*sqrt2*SE, got {em.calibration_tolerance(0.91, 500)}")

if failures:
    print("FAIL:\n  " + "\n  ".join(failures))
    sys.exit(1)
print("external_memory: all checks pass")
