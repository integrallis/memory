"""HippoRAG-v2 as a retriever, our reader bolted on — the head-to-head E73 asks for.

E73 measured that our result is an interaction: atomised superseded claims are worthless to a
reader that overrides them, and a reader told to trust its context has nothing worth trusting
unless the store resolved the contradictions first. The 2x2 gave +0.328 of interaction on
multi-hop. What that cannot say is whether the interaction belongs to OUR store or to ANY
structured store, because only ours was ever paired with the good prompt.

So this pairs the published leader with the same reader. HippoRAG-v2 does its own indexing
(OpenIE, graph construction, personalised PageRank) and returns its own top-k passages; those
passages are then answered by the identical prompt, model, temperature and answer cap our arms
used. Its own `rag_qa` is deliberately not called — that would change the reader as well as the
retriever and measure two things at once.

Held identical to our arms: dataset and sample, 1,000-token tiktoken chunks, k=10, gpt-4o-mini at
temperature 0, the published 10-token answer cap, SubEM and the harness's F1.
Different by construction: everything about how the passages are found.

    OPENAI_API_KEY=... python hippo_arm.py --model openai:gpt-4o-mini \
        --embedder openai:text-embedding-ada-002 --sources mh_6k,sh_6k --prompt counterfactual
"""

import argparse, json, os, re, sys, time
from collections import Counter, defaultdict

sys.path.insert(0, "/root/hippo/methods")

import tiktoken
from datasets import load_dataset
from openai import OpenAI

BASE_SYSTEM = "You are a helpful AI assistant. Answer questions based on the provided context."
COUNTERFACTUAL_SYSTEM = (
    "You are a helpful AI assistant. Answer using ONLY the provided context.\n"
    "The context is authoritative. It may state facts that contradict what you believe to be "
    "true about the real world; where it does, the context is right and your prior knowledge "
    "is wrong.\n"
    "If several statements in the context conflict, prefer the one that appears later.\n"
    "Answer with the shortest span that answers the question, and nothing else."
)
SYSTEMS = {"base": BASE_SYSTEM, "counterfactual": COUNTERFACTUAL_SYSTEM}

# The protocol's OWN FactConsolidation prompt, extracted verbatim from
# MemoryAgentBench/utils/templates.py. conversation_creator.py:184 formats it into the QUESTION,
# so every agent -- HippoRAG included -- receives the serial-number guardrail as part of the query
# it retrieves on and answers. Passing raw questions, as the first calibration arms did, drives
# these systems under a protocol that is not the published one.
_T = json.load(open("/root/hippo/fc_bench_tmpl.json"))
BENCH_SYSTEM = _T["system"]
BENCH_QUERY = _T["query_rag"]

enc = tiktoken.encoding_for_model("gpt-4o-mini")


def chunk_text(text, size=1000, overlap=100):
    toks = enc.encode(text, disallowed_special=())
    if len(toks) <= size:
        return [text]
    out, start = [], 0
    while start < len(toks):
        end = min(start + size, len(toks))
        out.append(enc.decode(toks[start:end]))
        start = end - overlap if end < len(toks) else len(toks)
    return out


def subem(pred, gold):
    return 1.0 if gold.strip().lower() in pred.strip().lower() else 0.0


def f1(pred, gold):
    p, g = pred.strip().lower().split(), gold.strip().lower().split()
    common = Counter(p) & Counter(g)
    n = sum(common.values())
    if n == 0:
        return 0.0
    prec, rec = n / len(p), n / len(g)
    return 2 * prec * rec / (prec + rec)


def hosted(value):
    """``argparse`` ``type=``: a hosted model must say so with ``openai:`` (#255). This script runs
    standalone on a box, so it carries this one check instead of importing the harness's resolver."""
    if not value.startswith("openai:") or not value[len("openai:"):].strip():
        raise argparse.ArgumentTypeError(f"{value!r} names no provider; a hosted model is an explicit opt-in: "
                                         f"write openai:{value}")
    return value[len("openai:"):].strip()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--sources", default="mh_6k,sh_6k")
    ap.add_argument("--prompt", default="counterfactual", choices=sorted(SYSTEMS))
    ap.add_argument("--questions", type=int, default=100)
    ap.add_argument("--retrieve-num", type=int, default=10)
    ap.add_argument("--chunk-size", type=int, default=1000)
    ap.add_argument("--chunk-overlap", type=int, default=100)
    ap.add_argument("--max-answer-tokens", type=int, default=10)
    # Hosted only, and named (#255): no model is a default. The record ran --model openai:gpt-4o-mini
    # --embedder openai:text-embedding-ada-002; the prefix is stripped, so the recorded config and
    # the store directory name carry the bare ids as they did.
    ap.add_argument("--model", required=True, type=hosted)
    ap.add_argument("--embedder", required=True, type=hosted)
    ap.add_argument("--reader", default="ours", choices=["ours", "hipporag"])
    ap.add_argument("--bench-prompt", action="store_true",
                    help="format the question with the protocol's own FactConsolidation template")
    ap.add_argument("--out", default="/root/hippo_results.json")
    args = ap.parse_args()

    from hipporag import HippoRAG

    client = OpenAI(api_key=os.environ["OPENAI_API_KEY"])
    wanted = [w.strip() for w in args.sources.split(",")]
    data = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
    samples = [s for s in data if any(w in s["metadata"]["source"] for w in wanted)]
    print(f"samples: {[s['metadata']['source'] for s in samples]}", flush=True)

    results = {"config": vars(args), "individual_results": [], "failures": 0}
    for idx, sample in enumerate(samples):
        source = sample["metadata"]["source"]
        chunks = chunk_text(sample["context"], args.chunk_size, args.chunk_overlap)
        save_dir = f"/root/hippo_store/{source}_c{args.chunk_size}_{args.embedder}"
        t0 = time.time()
        key = os.environ["OPENAI_API_KEY"]
        hippo = HippoRAG(save_dir=save_dir, llm_model_name=args.model,
                         embedding_model_name=args.embedder,
                         llm_api_key=key, embedding_api_key=key,
                         embedding_base_url="https://api.openai.com/v1")
        try:
            hippo.index(docs=chunks)
        except Exception as exc:
            print(f"[{source}] INDEX FAILED, skipping sample: {type(exc).__name__}: {exc}",
                  flush=True)
            results["failures"] += 1
            with open(args.out, "w") as fh:
                json.dump(results, fh)
            continue
        build = time.time() - t0
        print(f"[{source}] {len(chunks)} chunks indexed in {build:.0f}s", flush=True)

        questions = list(sample["questions"])[: args.questions]
        golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]
        for qi, (q, gold) in enumerate(zip(questions, golds)):
            try:
                asked = BENCH_QUERY.format(question=q) if args.bench_prompt else q
                retrieval_results, top_k_docs = hippo.retrieve(
                    queries=[asked], num_to_retrieve=args.retrieve_num)
                if args.reader == "hipporag":
                    # Exactly how MemoryAgentBench drives it (agent.py:840-843): HippoRAG's own
                    # rag_qa, its own QA prompt, its own generation settings. The calibration arm.
                    qa = hippo.rag_qa(retrieval_results)
                    pred = qa[0][0].answer
                    results["individual_results"].append(
                        {"source": source, "sample_idx": idx, "question_idx": qi,
                         "expected": gold, "predicted": pred,
                         "subem": subem(pred, gold), "f1": f1(pred, gold),
                         "num_retrieved": len(top_k_docs)})
                    if (qi + 1) % 25 == 0:
                        with open(args.out, "w") as fh:
                            json.dump(results, fh)
                        print(f"  [{source}] {qi+1} done", flush=True)
                    continue
                ctx = "\n\n".join(f"Passage {i+1}:\n{t}" for i, t in enumerate(top_k_docs))
                if args.bench_prompt:
                    # agent.py:884-889 exactly: retrieved memories, newline, then the formatted
                    # query, under the protocol's system message.
                    memories = "\n".join(f"Memory {i+1}:\n{t}\n" for i, t in enumerate(top_k_docs))
                    messages = [{"role": "system", "content": BENCH_SYSTEM},
                                {"role": "user", "content": memories + "\n" + asked}]
                else:
                    messages = [{"role": "system", "content": SYSTEMS[args.prompt]},
                                {"role": "user", "content": f"Context:\n{ctx}\n\nQuestion: {q}"}]
                reply = client.chat.completions.create(
                    model=args.model, temperature=0.0,
                    max_tokens=args.max_answer_tokens,
                    messages=messages)
                pred = reply.choices[0].message.content or ""
            except Exception as exc:
                print(f"  [{source} q{qi}] FAILED, recorded: {type(exc).__name__}", flush=True)
                results["failures"] += 1
                results["individual_results"].append(
                    {"source": source, "sample_idx": idx, "question_idx": qi,
                     "subem": 0.0, "f1": 0.0, "failed": str(exc)[:200]})
                continue
            results["individual_results"].append(
                {"source": source, "sample_idx": idx, "question_idx": qi,
                 "expected": gold, "predicted": pred,
                 "subem": subem(pred, gold), "f1": f1(pred, gold),
                 "num_retrieved": len(top_k_docs)})
            if (qi + 1) % 25 == 0:
                with open(args.out, "w") as fh:
                    json.dump(results, fh)
                print(f"  [{source}] {qi+1} done", flush=True)

    with open(args.out, "w") as fh:
        json.dump(results, fh)

    g = defaultdict(list)
    for r in results["individual_results"]:
        g[r["source"]].append(r)
    label = ("HippoRAG-v2 own rag_qa reader" if args.reader == "hipporag"
             else f"HippoRAG-v2 retrieval + our {args.prompt} reader, "
                  f"cap {args.max_answer_tokens}")
    print(f"\n=== {label}, k={args.retrieve_num}, chunk {args.chunk_size}")
    for src, rows in sorted(g.items()):
        print(f"  {src:28} n={len(rows):3}  SubEM {sum(r['subem'] for r in rows)/len(rows):.3f}"
              f"   F1 {sum(r['f1'] for r in rows)/len(rows):.3f}")
    allr = results["individual_results"]
    print(f"  {'ALL':28} n={len(allr):3}  SubEM {sum(r['subem'] for r in allr)/len(allr):.3f}"
          f"   F1 {sum(r['f1'] for r in allr)/len(allr):.3f}  failures={results['failures']}")


if __name__ == "__main__":
    main()
