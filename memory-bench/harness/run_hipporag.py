#!/usr/bin/env python3
"""HippoRAG-v2 as a pure retriever, under our protocol, on the frozen build's terms.

The competitive arm. Everything except retrieval is imported from `run_memory_bench` rather than
reimplemented: the chunker, the reader, the system prompts, the answer cap, and the SubEM/F1
scorer are the same objects the other arms use. Only the retriever differs, which is the whole
point — a comparison where the reader or the cap also moved would measure the reader.

`rag_qa` is deliberately NOT called. HippoRAG ships its own question-answering path; using it
would compare two readers rather than two memories. We call `retrieve()` and hand the passages to
our reader, exactly as the campaign did.

Why this file exists: the campaign's competitive number was produced on a bench box that no longer
exists, so it is development-campaign data while every other number in the paper now comes from
one frozen artifact. Until this runs, the paper has no frozen-build competitive comparison, and
the attack-surface audit lists that as the most damaging open line.

Usage (OPENAI_API_KEY in env):

    python run_hipporag.py --prompt production-example --retrieve-num 40 \
        --chunk-size 1000 --max-answer-tokens 10 --max-questions 100 --run-tag hippo-r1
"""
from __future__ import annotations

import argparse
import json
import os
import time
from datetime import datetime, timezone
from pathlib import Path

from datasets import load_dataset

import run_memory_bench as bench


def build_index(chunks, work_dir, llm_model, embed_model):
    """Index one sample's chunks with HippoRAG's own OpenIE and graph construction.

    Imported lazily so that a missing HippoRAG install fails here, with a clear message, rather
    than at import time in a module the other arms also load.
    """
    from hipporag import HippoRAG
    from hipporag.utils.config_utils import BaseConfig

    # response_format defaults to None in HippoRAG's own BaseConfig, so OpenIE asks a chat model
    # for JSON without requesting JSON mode. On this stack every chunk then fails to parse
    # ("response does not contain a valid JSON object with 'named_entities'") and index() raises.
    # Setting it is a configuration of THEIR system through THEIR config object, not a patch to
    # their code, and it is recorded in DEVIATIONS.md because it is a departure from stock
    # defaults and therefore a candidate explanation if these numbers look wrong.
    config = BaseConfig(
        save_dir=str(work_dir),
        llm_name=llm_model,
        embedding_model_name=embed_model,
        response_format={"type": "json_object"},
        # One chunk of sample 1 still failed NER with JSON mode on, deterministically (same chunk
        # id, temperature 0, both prompts). HippoRAG raises on ANY failed chunk, so one bad chunk
        # in 36 aborts the whole sample and would have scored it zero. The cause is the 512-token
        # NER cap truncating a long entity list; the truncation repair path exists but does not
        # always recover. Quadrupled, which is more headroom for the competitor, not less.
        openie_ner_max_tokens=2048,
        openie_triple_max_tokens=4096,
    )
    store = HippoRAG(global_config=config)
    store.index(docs=list(chunks))
    return store


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--competency", default="Conflict_Resolution")
    parser.add_argument("--prompt", default="production-example",
                        choices=sorted(bench.SYSTEM_PROMPTS) + ["bench"])
    parser.add_argument("--retrieve-num", type=int, default=40)
    parser.add_argument("--chunk-size", type=int, default=1000)
    parser.add_argument("--chunk-overlap", type=int, default=bench.CHUNK_OVERLAP)
    parser.add_argument("--max-answer-tokens", type=int, default=10)
    parser.add_argument("--max-questions", type=int, default=100)
    parser.add_argument("--model", default="gpt-4o-mini",
                        help="the READER, held identical to the other arms")
    parser.add_argument("--hippo-llm", default="gpt-4o-mini",
                        help="HippoRAG's own OpenIE model; its choice, not our reader")
    parser.add_argument("--hippo-embed", default="text-embedding-3-large",
                        help="the embedder that reproduced its published row in calibration")
    parser.add_argument("--sources", default=None)
    parser.add_argument("--run-tag", default=None)
    parser.add_argument("--output-dir", default="./results")
    parser.add_argument("--work-dir", default="/tmp/hipporag-work")
    args = parser.parse_args()

    if not os.environ.get("OPENAI_API_KEY"):
        raise SystemExit("FATAL: OPENAI_API_KEY is not set; HippoRAG's OpenIE needs it.")

    tag = args.run_tag or datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
    print(f"HippoRAG-v2 arm — reader {args.model}, prompt {args.prompt}, "
          f"k={args.retrieve_num}, chunk={args.chunk_size}, cap={args.max_answer_tokens}")
    print("retrieve() only; rag_qa is not called, so the reader is held identical to our arms.")

    samples = list(load_dataset("ai-hyz/MemoryAgentBench", split=args.competency))
    if args.sources:
        wanted = [s.strip() for s in args.sources.split(",") if s.strip()]
        samples = [s for s in samples
                   if any(w in s["metadata"]["source"] for w in wanted)]
    print(f"samples: {len(samples)} — "
          + ", ".join(s["metadata"]["source"] for s in samples))

    # The reader, borrowed whole. base_url is unused on this path: we never call the memory
    # server, we only use its client's answer() and the prompts behind it.
    reader = bench.MemoryServerClient(
        "http://localhost:0", args.competency, args.model, args.retrieve_num, args.prompt,
        max_answer_tokens=args.max_answer_tokens,
    )

    per_sample = {}
    rows = []
    for index, sample in enumerate(samples):
        source = sample["metadata"]["source"]
        chunks = bench.chunk_text(sample["context"], args.chunk_size, args.chunk_overlap)
        work = Path(args.work_dir) / f"{tag}_{index}"
        work.mkdir(parents=True, exist_ok=True)

        started = time.time()
        store = build_index(chunks, work, args.hippo_llm, args.hippo_embed)
        print(f"sample {index} ({source}): indexed {len(chunks)} chunks "
              f"in {time.time() - started:.0f}s", flush=True)

        questions = list(zip(sample["questions"], sample["answers"]))[: args.max_questions]
        correct = 0
        f1_total = 0.0
        failures = 0
        for question, gold in questions:
            try:
                results = store.retrieve(queries=[question], num_to_retrieve=args.retrieve_num)
                passages = results[0].docs
                context = "\n".join(passages)
                prediction = reader.answer(question, context)
            except Exception as error:  # noqa: BLE001 - a failed question is a failure, not a stop
                failures += 1
                rows.append({"source": source, "question": question, "error": str(error)})
                continue
            scores = bench.evaluate_answer(prediction, gold)
            correct += scores["subem"]
            f1_total += scores["f1"]
            rows.append({"source": source, "question": question, "gold": gold,
                         "prediction": prediction, **scores})

        scored = len(questions) - failures
        subem = 100.0 * correct / scored if scored else 0.0
        f1 = 100.0 * f1_total / scored if scored else 0.0
        per_sample[source] = {"subem": subem, "f1": f1, "n": scored, "failures": failures}
        print(f"  {source}: SubEM {subem:.2f}% F1 {f1:.2f}% (n={scored}, failures={failures})",
              flush=True)

    total_n = sum(v["n"] for v in per_sample.values())
    overall = (sum(v["subem"] * v["n"] for v in per_sample.values()) / total_n) if total_n else 0.0
    overall_f1 = (sum(v["f1"] * v["n"] for v in per_sample.values()) / total_n) if total_n else 0.0
    print(f"\n{args.competency}: SubEM {overall:.2f}%  F1 {overall_f1:.2f}%  (n={total_n})")

    out = Path(args.output_dir)
    out.mkdir(parents=True, exist_ok=True)
    path = out / f"hipporag_{args.competency}_{tag}.json"
    path.write_text(json.dumps({
        "arm": "hipporag-v2",
        "config": vars(args),
        "per_sample": per_sample,
        "overall": {"subem": overall, "f1": overall_f1, "n": total_n},
        "rows": rows,
    }, indent=2))
    print(f"saved: {path}")


if __name__ == "__main__":
    main()
