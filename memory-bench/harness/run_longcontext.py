#!/usr/bin/env python3
"""The long-context arm: whole haystack in the prompt, no memory at all.

Why this exists. The strongest row published on this competency is a long-context model holding
no memory system — reported at 53.0. Every time we cited it we had to label it *published, not
measured*, which under our own protocol means it could never enter a comparison. This measures it
ourselves so the comparison is licensed.

It is not a reproduction of the published row: a different model, and a different decoding budget.
It is the same *arm* — a model given the entire context and no retrieval, no index, no memory —
run under our reader prompt, our answer cap, and our scorer, so it sits beside our numbers rather
than beside a citation.

The reader, prompt, cap and scorer are imported from `run_memory_bench`, so the only thing that
differs from our own arms is that the context is the whole haystack instead of retrieved memories.

Samples whose haystack exceeds the model's window are reported as skipped, with the count, rather
than silently truncated: a truncated haystack measures a different corpus.
"""
from __future__ import annotations

import argparse
import home_paths
import json
import os
from datetime import datetime, timezone
from pathlib import Path

import tiktoken
from datasets import load_dataset

import model_ids
import run_memory_bench as bench


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--competency", default="Conflict_Resolution")
    parser.add_argument("--prompt", default="production-example",
                        choices=sorted(bench.SYSTEM_PROMPTS) + ["bench"])
    parser.add_argument("--model", default=None, type=model_ids.option("--model"),
                        help="a long-context model: local:<id>, or hosted by opt-in as openai:<dated snapshot>; "
                             "unset, the local $MEMORY_BENCH_LOCAL_MODEL or a refusal (#255). The arm was run "
                             "with openai:gpt-4.1-mini-2025-04-14, which carries ~1M tokens")
    parser.add_argument("--context-limit", type=int, default=900_000,
                        help="refuse a sample above this many tokens rather than truncate it")
    parser.add_argument("--max-answer-tokens", type=int, default=10)
    parser.add_argument(
        "--reasoning-answer-tokens", type=int, default=2048,
        help="completion budget for reasoning models (gpt-5/o1/o3), which spend it on hidden "
             "reasoning before answering. Measured 2026-09-12: gpt-5-mini returns '' at caps of "
             "10, 64 and 256 and answers only at 1024. A reasoning model run at our 10-token cap "
             "scores 0.00 by construction, so this budget is NOT matched to the other arms and "
             "the resulting number must not be quoted as though it were.")
    parser.add_argument("--max-questions", type=int, default=100)
    parser.add_argument("--sources", default=None)
    parser.add_argument("--run-tag", default=None)
    parser.add_argument("--output-dir", default="./results")
    args = parser.parse_args()
    model_ids.resolve_args(args, model="--model")

    tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
    print(f"Long-context arm — model {args.model}, prompt {args.prompt}, "
          f"cap {args.max_answer_tokens}, limit {args.context_limit} tokens")
    print("No memory, no retrieval, no index: the whole haystack is the context.")

    samples = list(load_dataset("ai-hyz/MemoryAgentBench", split=args.competency))
    if args.sources:
        wanted = [s.strip() for s in args.sources.split(",") if s.strip()]
        samples = [s for s in samples if any(w in s["metadata"]["source"] for w in wanted)]
    print(f"samples: {len(samples)} — "
          + ", ".join(s["metadata"]["source"] for s in samples), flush=True)

    encoding = tiktoken.get_encoding("o200k_base")
    reader = bench.MemoryServerClient(
        "http://localhost:0", args.competency, args.model, 0, args.prompt,
        max_answer_tokens=args.max_answer_tokens,
        reasoning_answer_tokens=args.reasoning_answer_tokens,
    )
    if model_ids.is_reasoning(args.model):
        print(f"!!! PROTOCOL DEVIATION: {args.model} is a reasoning model. It is being given "
              f"{args.reasoning_answer_tokens} completion tokens, not the {args.max_answer_tokens} "
              f"this protocol's other arms receive, because at {args.max_answer_tokens} it returns "
              f"an empty string and would score 0.00 by construction. This arm is NOT "
              f"budget-matched and its number must carry that caveat wherever it is quoted.",
              flush=True)

    per_sample = {}
    skipped = {}
    rows = []
    for sample in samples:
        source = sample["metadata"]["source"]
        context = sample["context"]
        size = len(encoding.encode(context))
        if size > args.context_limit:
            # Reported, never truncated. A shortened haystack is a different corpus, and a score
            # from one would not be comparable to the arms that saw all of it.
            skipped[source] = size
            print(f"  {source}: SKIPPED — {size} tokens exceeds the {args.context_limit} limit",
                  flush=True)
            continue

        questions = list(zip(sample["questions"], sample["answers"]))[: args.max_questions]
        correct = f1_total = 0.0
        failures = 0
        for question, gold in questions:
            try:
                prediction = reader.answer(question, context)
            except Exception as error:  # noqa: BLE001 — a failed question is a failure, not a stop
                failures += 1
                rows.append({"source": source, "question": question, "error": model_ids.redact(error)})
                continue
            scores = bench.evaluate_answer(prediction, gold)
            correct += scores["subem"]
            f1_total += scores["f1"]
            rows.append({"source": source, "question": question, "gold": gold,
                         "prediction": prediction, **scores})

        scored = len(questions) - failures
        subem = 100.0 * correct / scored if scored else 0.0
        f1 = 100.0 * f1_total / scored if scored else 0.0
        per_sample[source] = {"subem": subem, "f1": f1, "n": scored,
                              "failures": failures, "context_tokens": size}
        print(f"  {source}: SubEM {subem:.2f}% F1 {f1:.2f}% "
              f"(n={scored}, failures={failures}, {size} ctx tokens)", flush=True)

    total_n = sum(v["n"] for v in per_sample.values())
    overall = sum(v["subem"] * v["n"] for v in per_sample.values()) / total_n if total_n else 0.0
    overall_f1 = sum(v["f1"] * v["n"] for v in per_sample.values()) / total_n if total_n else 0.0
    print(f"\n{args.competency}: SubEM {overall:.2f}%  F1 {overall_f1:.2f}%  (n={total_n})")
    if skipped:
        print(f"SKIPPED {len(skipped)} sample(s) over the context limit: "
              + ", ".join(f"{k}={v}" for k, v in skipped.items()))
        print("The mean above covers only the samples that fit and is NOT comparable to an "
              "8-sample mean.")

    out = Path(args.output_dir)
    out.mkdir(parents=True, exist_ok=True)
    path = out / f"longcontext_{args.competency}_{tag}.json"
    path.write_text(json.dumps({
        "arm": "long-context-no-memory",
        "config": home_paths.scrub_values(vars(args)),
        "reader_model": args.model,
        "reader_models_resolved": dict(reader.response_models),
        "models": model_ids.provenance(),
        "per_sample": per_sample,
        "skipped": skipped,
        "overall": {"subem": overall, "f1": overall_f1, "n": total_n},
        "rows": rows,
    }, indent=2))
    print(f"saved: {home_paths.display(path)}")


if __name__ == "__main__":
    main()
