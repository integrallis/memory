"""The no-retrieval control for EventQA, which is 75% of our Accurate_Retrieval headline.

E12 reports Accurate_Retrieval at SubEM 0.7885 over 2,000 questions, with eventqa_65536 at 0.954
and eventqa_131072 at 0.894. Reading the data rather than the score shows why those numbers need a
control before they mean what they look like: **EventQA is six-way multiple choice and all six
options are printed in the question.** Verified 2026-09-06 — the gold string is contained in its
own question in 100 of 100 questions of the sample inspected. Fifteen of the twenty-two
Accurate_Retrieval samples are EventQA, so 1,500 of those 2,000 questions are of this shape.

That does not make the score fake. It makes it uninterpretable without knowing what the same
questions score with no memory at all, because SubEM asks whether the gold is a substring of the
prediction and the prediction is chosen from a list the model was handed. A system that retrieved
nothing and guessed well would post a number here, and nothing in our results file would say so.

The distractors are one-word paraphrase edits — mother / brother / cousin / uncle / father /
grandfather — so this is fine-grained discrimination rather than a giveaway, and the underlying
novels have had their character names altered, which is the benchmark defending itself against
parametric recall. Both facts argue the task is real. Neither tells us the size of the retrieval
effect, which is the only thing our number is supposed to be about.

Three controls, cheapest first:

  random    pick uniformly from the printed options — the floor, computed from the actual option
            counts rather than assumed to be one in six
  lexical   pick the option most similar to the events already listed in the question, BM25, no
            book text at all — what a system with no memory and no model can score
  blind     gpt-4o-mini given the question and nothing else: no retrieval, no context, no memory.
            This is the number our 0.954 has to be read against, and it costs money, so it is
            behind a flag that prints the call count before spending anything.

    python eventqa_control.py                          # random + lexical, free
    python eventqa_control.py --blind --questions 50   # adds the model control
"""

import argparse
import ast
import re
import sys

from concurrent.futures import ThreadPoolExecutor

from datasets import load_dataset

from icl_granularity import Bm25

import model_ids

HEADER = "possible subsequent events"
FOOTER = "Your task is to choose"


def options_of(question):
    """The printed candidate list, or None if this question is not multiple choice.

    The block is a Python list literal, and it is single-quoted in some questions and
    double-quoted in others — a regex written against one of those spellings parsed 14 of 50
    questions and produced a table that looked like a measurement of EventQA and was a measurement
    of my quoting assumption. It is delimited by its surrounding prose and evaluated as the literal
    it is, and the caller checks coverage rather than trusting this.
    """
    start = question.find(HEADER)
    if start < 0:
        return None
    body = question[start + len(HEADER):]
    end = body.find(FOOTER)
    if end >= 0:
        body = body[:end]
    open_at, close_at = body.find("["), body.rfind("]")
    if open_at < 0 or close_at <= open_at:
        return None
    try:
        parsed = ast.literal_eval(body[open_at:close_at + 1])
    except (ValueError, SyntaxError):
        return None
    return [str(p) for p in parsed] if isinstance(parsed, (list, tuple)) and parsed else None


def prior_events(question):
    """The 'events that have already occurred' list — the only evidence a blind system has."""
    head = question.split("Below is a list of possible subsequent events")[0]
    return "\n".join(re.findall(r"(?m)^\s*\d+\.\s+(.*)$", head))


def subem(prediction, gold):
    return 1.0 if gold.strip().lower() in prediction.strip().lower() else 0.0


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--competency", default="Accurate_Retrieval")
    ap.add_argument("--sources", default="eventqa")
    ap.add_argument("--samples", type=int, default=2, help="samples per source")
    ap.add_argument("--questions", type=int, default=50)
    ap.add_argument("--blind", action="store_true", help="also run the paid no-context model control")
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the --blind control's model: local:<id>, or hosted by opt-in as openai:<dated snapshot> "
                         "(the measured control: openai:gpt-4o-mini-2024-07-18); unset, the local "
                         "$MEMORY_BENCH_LOCAL_MODEL or a refusal (#255)")
    ap.add_argument("--workers", type=int, default=8)
    args = ap.parse_args()
    if args.blind:  # the free controls call no model
        model_ids.resolve_args(args, model="--model")

    data = [s for s in load_dataset("ai-hyz/MemoryAgentBench", split=args.competency)
            if args.sources in (s["metadata"].get("source") or "")]
    picked, per_source = [], {}
    for s in data:
        src = s["metadata"]["source"]
        if per_source.get(src, 0) >= args.samples:
            continue
        per_source[src] = per_source.get(src, 0) + 1
        picked.append(s)

    client = None
    if args.blind:
        calls = sum(min(args.questions, len(s["questions"])) for s in picked)
        print(f"blind control will make {calls} {args.model} calls with no context attached.")
        client = model_ids.client(args.model)

    for sample in picked:
        source = sample["metadata"]["source"]
        questions = list(sample["questions"])[: args.questions]
        golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]

        scored = [(q, g, options_of(q)) for q, g in zip(questions, golds)]
        mc = [(q, g, o) for q, g, o in scored if o]
        multiple_choice = len(mc) == len(scored)
        print(f"\n=== {source}: {len(mc)}/{len(scored)} questions are multiple choice")

        if mc and not multiple_choice:
            # Loud, not a footnote. A control whose parser silently drops part of the question set
            # is the exact failure this file was written to catch somewhere else.
            print(f"    WARNING: {len(scored) - len(mc)} question(s) had no parsable option list; "
                  f"the multiple-choice rows cover only the parsed subset")

        if mc:
            sizes = sorted({len(o) for _, _, o in mc})
            contained = sum(1 for q, g, _ in mc if g.strip().lower() in q.lower())
            print(f"    options per question: {sizes};  gold printed in its own question: "
                  f"{contained}/{len(mc)}")

            # Random is reported as its expectation rather than sampled, so the floor does not
            # wobble from run to run and get mistaken for a difference.
            expected = sum(1.0 / len(o) for _, _, o in mc) / len(mc)

            lex = 0
            for q, g, opts in mc:
                index = Bm25(opts)
                ranked = index.search(prior_events(q), 1)
                pick = opts[ranked[0]] if ranked else opts[0]
                lex += subem(pick, g)

            print(f"    random (expected)          {expected:.3f}")
            print(f"    lexical, no book text      {lex/len(mc):.3f}")
        else:
            # Free-text sources get the blind control too, and it is NOT safely assumed to be
            # zero: RULER is built on SQuAD and LongMemEval on everyday dialogue, so a model with
            # no memory at all still answers some of them out of what it already knows. Assuming
            # zero here would have understated the floor and overstated our own margin.
            print("    free-text source — random and lexical do not apply; blind is not zero")

        blind_over = mc if mc else [(q, g, None) for q, g, _ in scored]

        if args.blind and client:
            def ask(item):
                i, (q, g, _) = item
                try:
                    # Prompt-identical to the harness (run_memory_bench.answer, lines 358-365)
                    # with the retrieved context emptied. A bare prompt would make the blind
                    # number and the measured number differ in two things at once, and the
                    # subtraction between them would mean nothing.
                    reply = client.chat.completions.create(
                        model=args.model, timeout=120, temperature=0.0, max_tokens=2000,
                        messages=[
                            {"role": "system", "content": "You are a helpful AI assistant. "
                             "Answer questions based on the provided context."},
                            {"role": "user", "content": f"Context:\n\n\nQuestion: {q}"},
                        ])
                    return subem(reply.choices[0].message.content or "", g)
                except Exception as exc:
                    print(f"      question {i} failed: {type(exc).__name__}", file=sys.stderr)
                    return None

            # Concurrency only; every call is independent and the score is a mean, so this
            # changes wall clock and nothing else. Failures return None and are counted rather
            # than scored as wrong -- a timeout is missing data, not a wrong answer.
            with ThreadPoolExecutor(max_workers=args.workers) as pool:
                scores = list(pool.map(ask, enumerate(blind_over)))
            got = [x for x in scores if x is not None]
            failed = len(scores) - len(got)
            print(f"    blind model, no context    {sum(got)/max(1, len(got)):.3f}"
                  f"   (n={len(got)}" + (f", {failed} failed)" if failed else ")")
                  + "  <- read our measured score against THIS, not against zero")


if __name__ == "__main__":
    main()
