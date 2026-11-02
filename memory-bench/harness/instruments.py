#!/usr/bin/env python3
"""Instruments shared by the judged runners (run_longmemeval.py, run_locomo.py), so a setting means
the same thing on every code path (#76; W1.8 adds the cost and latency columns here).

- `cutoff_plan`: the k values one retrieval is read at (a budget curve from one ingestion).
- `SufficiencyJudge`: does the retrieved context alone contain what the gold answer needs?
"""

import collections
import time

from openai import OpenAI

import model_ids
import run_memory_bench as bench


SUFFICIENCY_PROMPT = (
    "Below are excerpts retrieved from a long conversation history between a user and an assistant, "
    "then a question asked later, and the correct answer to it.\n\n"
    "Decide whether the excerpts ALONE contain the information a careful reader needs to produce that "
    "correct answer. Do not use anything you know from outside the excerpts. If the answer requires "
    "combining several excerpts, that counts as contained if every needed piece is present. If a "
    "needed piece is missing, or the excerpts only hint at it, answer no.\n\n"
    "Excerpts:\n{history}\n\nQuestion: {question}\nCorrect answer: {answer}\n\n"
    "Do the excerpts alone contain what is needed to answer correctly? Answer yes or no, then one "
    "sentence naming the excerpt or the missing piece."
)


class SufficiencyJudge:
    """Judges the retrieved context, not the reader's answer: does what was retrieved contain what
    the correct answer needs? (#76; the mem0 suite's retrieval mode is the reference shape, the
    prompt above is ours.) Read beside the answer judge it separates retrieval failures from reader
    failures, which recall@k cannot do because recall counts evidence sessions, not sufficiency."""

    def __init__(self, model):
        self.model = model_ids.require_dated(model, "--judge-model")
        self.client = OpenAI(timeout=bench.OPENAI_TIMEOUT_SECONDS, max_retries=0)
        self.response_models = collections.Counter()
        self.retries = 0

    def judge(self, question, answer, history):
        prompt = SUFFICIENCY_PROMPT.format(history=history, question=question, answer=answer)
        for attempt in range(bench.OPENAI_ATTEMPTS):
            try:
                response = self.client.chat.completions.create(
                    model=self.model, messages=[{"role": "user", "content": prompt}],
                    n=1, temperature=0, max_tokens=80)
                self.response_models[getattr(response, "model", None) or "(unreported)"] += 1
                text = (response.choices[0].message.content or "").strip()
                return text.lower().startswith("yes"), text
            except Exception as exc:  # noqa: BLE001 - transport faults are the point
                self.retries += 1
                if attempt == bench.OPENAI_ATTEMPTS - 1:
                    raise
                wait = 2 ** attempt
                print(f"    [sufficiency] attempt {attempt + 1} failed ({exc}); retrying in {wait}s", flush=True)
                time.sleep(wait)
        raise RuntimeError("unreachable")


def cutoff_plan(retrieve_num, cutoffs):
    """The k values one retrieval is read at: the arm's own k always, plus --cutoffs, ascending and
    unique. Retrieval happens once at the largest; the reader and judge run once per value, so a
    budget curve costs reader calls, never a second ingestion (mem0's suite evaluates 10/20/50/200
    from one retrieval the same way)."""
    plan = {int(retrieve_num)}
    for c in (cutoffs or "").split(","):
        c = c.strip()
        if c:
            if not c.isdigit() or int(c) < 1:
                raise ValueError(f"--cutoffs must be positive integers, got {c!r}")
            plan.add(int(c))
    return sorted(plan)




def sufficiency_metrics(rows, type_key, label_key, exclude=lambda r: False):
    """Sufficiency rate per type and the four-way agreement with the answer judge: sufficient and
    correct, sufficient and wrong (a reader failure), insufficient and correct (a guess or a leak),
    insufficient and wrong (a retrieval failure). `exclude` names the rows the judge does not apply
    to (LongMemEval abstention questions, LoCoMo's adversarial category: there the right behaviour is
    to find nothing, which this judge does not ask about)."""
    by_type = collections.defaultdict(list)
    cells = collections.Counter()
    for r in rows:
        if r.get("sufficient") is None or exclude(r):
            continue
        by_type[str(r[type_key])].append(1 if r["sufficient"] else 0)
        if r.get(label_key) is not None:
            cells[("sufficient" if r["sufficient"] else "insufficient") + "_" + ("correct" if r[label_key] else "wrong")] += 1
    judged = sum(cells.values())
    total = sum(len(v) for v in by_type.values())
    return {
        "metric": "retrieval sufficiency (a judge reads the retrieved context and the gold answer; rows the judge does not apply to excluded)",
        "per_type": {k: sum(v) / len(v) for k, v in sorted(by_type.items())},
        "per_type_n": {k: len(v) for k, v in sorted(by_type.items())},
        "overall": (sum(x for v in by_type.values() for x in v) / total) if total else None,
        "agreement": dict(cells),
        "reader_failure_rate": (cells["sufficient_wrong"] / judged) if judged else None,
        "retrieval_failure_rate": (cells["insufficient_wrong"] / judged) if judged else None,
        "n": judged,
    }
