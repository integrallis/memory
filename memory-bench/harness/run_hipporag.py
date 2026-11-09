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

Usage (the hosted key is read from projects/.env, or the environment on a bench box):

    python run_hipporag.py --model openai:gpt-4o-mini-2024-07-18 \
        --hippo-llm openai:gpt-4o-mini-2024-07-18 --hippo-embed openai:text-embedding-3-large \
        --prompt production-example --retrieve-num 40 \
        --chunk-size 1000 --max-answer-tokens 10 --max-questions 100 --run-tag hippo-r1
"""
from __future__ import annotations

import argparse
import home_paths
import json
import os
import time
from datetime import datetime, timezone
from pathlib import Path

from datasets import load_dataset

import model_ids
import run_memory_bench as bench


def build_index(chunks, work_dir, llm_model, embed_model):
    """Index one sample's chunks with HippoRAG's own OpenIE and graph construction.

    Imported lazily so that a missing HippoRAG install fails here, with a clear message, rather
    than at import time in a module the other arms also load.
    """
    from hipporag import HippoRAG
    from hipporag.utils.config_utils import BaseConfig

    _install_ner_retry()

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
        # The failing chunks are dense lists of ~40 numbered facts; NER emits an entity list
        # that overran the 512-token default AND the 2048 I first raised it to, truncating the
        # JSON deterministically. Raised to the model's practical output ceiling so the cap is
        # not the binding constraint. Retry cannot help a deterministic truncation -- that was a
        # wrong diagnosis on our part, kept in DEVIATIONS.md rather than quietly dropped.
        openie_ner_max_tokens=8192,
        openie_triple_max_tokens=16000,
    )
    store = HippoRAG(global_config=config)
    store.index(docs=list(chunks))
    return store


def _install_ner_retry(attempts: int = 5, base_delay: float = 5.0):
    """Retry a chunk whose NER failed, instead of letting one chunk kill the sample.

    HippoRAG raises if ANY chunk fails NER, so a single malformed model response aborts a whole
    sample. Measured across four runs of the same eight samples: roughly half died this way, and
    a DIFFERENT chunk id failed each time. That non-determinism is the important part — the
    failure is a transient bad response, not a chunk the model cannot handle, so the correct fix
    is to ask again rather than to drop evidence.

    Dropping the chunk was the alternative and it is worse: it silently removes passages from the
    competitor's index, biasing against them by an amount nobody can see. Retrying preserves every
    chunk; if retries are exhausted the run still fails loudly, which is the honest outcome.

    Patched here, in our driver, rather than in their source tree: their checkout stays pristine
    and the deviation lives where a reader of this arm will find it.
    """
    from hipporag.information_extraction import openie_openai as oie

    if getattr(oie.OpenIE, "_ner_retry_installed", False):
        return
    original = oie.OpenIE.ner

    def _flatten(values):
        """Flatten one level of nesting and drop anything unhashable."""
        out = []
        for value in values:
            if isinstance(value, (list, tuple, set)):
                out.extend(str(v) for v in value)
            elif isinstance(value, (str, int, float)):
                out.append(str(value))
        return out

    def ner_with_retry(self, chunk_key, passage):
        result = original(self, chunk_key, passage)
        for attempt in range(1, attempts):
            error = result.metadata.get("error")
            if not error:
                return result

            # The real defect, found only after printing the exception text instead of guessing
            # at it three times. The model sometimes returns `named_entities` containing a NESTED
            # LIST, and HippoRAG does `dict.fromkeys(entities)` on it, which raises TypeError:
            # unhashable type: 'list'. finish_reason is 'stop', so the response is complete and
            # well-formed JSON -- it simply has a shape their parser does not accept. No number of
            # retries and no backoff can fix a deterministic type error.
            if "unhashable" in str(error) and result.response:
                try:
                    payload = json.loads(result.response)
                    entities = _flatten(payload.get("named_entities", []))
                    fixed = list(dict.fromkeys(entities))
                    print(f"    NER repaired {chunk_key}: flattened nested entity list "
                          f"-> {len(fixed)} entities", flush=True)
                    metadata = dict(result.metadata)
                    metadata.pop("error", None)
                    return type(result)(chunk_id=chunk_key, response=result.response,
                                        unique_entities=fixed, metadata=metadata)
                except Exception as repair_failed:  # noqa: BLE001
                    print(f"    NER repair failed for {chunk_key}: {model_ids.redact(repr(repair_failed))}", flush=True)

            delay = base_delay * (3 ** (attempt - 1))
            print(f"    NER retry {attempt}/{attempts - 1} for {chunk_key} "
                  f"after {delay:.0f}s: {error!r} "
                  f"finish={result.metadata.get('finish_reason')!r}", flush=True)
            time.sleep(delay)
            result = original(self, chunk_key, passage)
        if result.metadata.get("error"):
            print(f"    NER EXHAUSTED for {chunk_key}: {result.metadata.get('error')!r}",
                  flush=True)
        return result

    oie.OpenIE.ner = ner_with_retry
    oie.OpenIE._ner_retry_installed = True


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
    parser.add_argument("--model", default=None, type=model_ids.option("--model"),
                        help="the READER, held identical to the other arms: local:<id>, or hosted by opt-in as "
                             "openai:<dated snapshot>; unset, the local $MEMORY_BENCH_LOCAL_MODEL or a refusal")
    parser.add_argument("--hippo-llm", default=None, type=model_ids.option("--hippo-llm"),
                        help="HippoRAG's own OpenIE model, required and hosted only (openai:<dated snapshot>): "
                             "its choice, not our reader, but pinned like everything else so its number can be "
                             "compared later. The calibrated arm used openai:gpt-4o-mini-2024-07-18")
    parser.add_argument("--hippo-embed", default=None, type=model_ids.option("--hippo-embed", dated=False),
                        help="HippoRAG's embedder, required and hosted only; openai:text-embedding-3-large "
                             "reproduced its published row in calibration")
    parser.add_argument("--sources", default=None)
    parser.add_argument("--run-tag", default=None)
    parser.add_argument("--output-dir", default="./results")
    parser.add_argument("--work-dir", default="/tmp/hipporag-work")
    args = parser.parse_args()
    # HippoRAG builds its own clients from these names, so this runner has no local route for them
    # (not wired, #255): they are named, hosted, or the run stops before anything is spent.
    for flag, value in (("--hippo-llm", args.hippo_llm), ("--hippo-embed", args.hippo_embed)):
        if value is None or value.local:
            raise SystemExit(f"{flag} is required and must name a hosted model with openai: (HippoRAG builds its "
                             "own clients, and no local route is wired for them in this runner). The calibrated "
                             "arm: --hippo-llm openai:gpt-4o-mini-2024-07-18 --hippo-embed "
                             "openai:text-embedding-3-large")
    model_ids.resolve_args(args, model="--model", hippo_llm="--hippo-llm",
                           hippo_embed=("--hippo-embed", "embedding"))
    # HippoRAG's OpenAI client reads its key from the environment; it is handed the hosted key the
    # resolver reads, never printed.
    os.environ["OPENAI_API_KEY"] = model_ids.hosted_key()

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
        "config": home_paths.scrub_values(vars(args)),
        "reader_model": args.model,
        "reader_models_resolved": dict(reader.response_models),
        "models": model_ids.provenance(),
        "per_sample": per_sample,
        "overall": {"subem": overall, "f1": overall_f1, "n": total_n},
        "rows": rows,
    }, indent=2))
    print(f"saved: {home_paths.display(path)}")


if __name__ == "__main__":
    main()
