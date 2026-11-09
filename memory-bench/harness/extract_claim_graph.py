"""Extracts a real claim graph from the conflict-resolution sample, triples and all.

The centrality experiment needs a graph with the shape our pipeline actually produces — a claim
graph whose objects are values and whose subjects are entities — not a hand-built fixture that
would agree with whatever hypothesis built it.

The extractor is named on the command line (#255): local:<id>, or a hosted model by opt-in. The
graph the centrality experiment used was extracted with openai:gpt-4o-mini-2024-07-18:

    python extract_claim_graph.py [SAMPLE [CHUNKS]] --model openai:gpt-4o-mini-2024-07-18
"""

import argparse
import json
import re
from concurrent.futures import ThreadPoolExecutor

import tiktoken
from datasets import load_dataset

import model_ids

LEAD = ("is-a-", "was-a-", "is-an-", "was-an-", "is-", "was-", "were-", "are-", "has-", "have-",
        "had-")
TAIL = ("-of", "-to")


def norm(value):
    return re.sub(r"\s+", "-", value.strip().lower())


def canon(p):
    changed = True
    while changed:
        changed = False
        for lead in LEAD:
            if p.startswith(lead) and len(p) > len(lead) + 2:
                p = p[len(lead):]; changed = True; break
        for tail in TAIL:
            if p.endswith(tail) and len(p) > len(tail) + 2:
                p = p[: -len(tail)]; changed = True; break
    return p


def extract(client, model, instruction, chunk):
    try:
        response = client.chat.completions.create(
            model=model, temperature=0.0,
            messages=[{"role": "system", "content": instruction}, {"role": "user", "content": chunk}])
        content = response.choices[0].message.content
    except Exception as exc:
        print(f"  chunk failed: {model_ids.redact(exc)}", flush=True)
        return []
    out = []
    for line in content.split("\n"):
        parts = line.split("|")
        if len(parts) < 5:
            continue
        subject, predicate, object_ = norm(parts[0]), canon(norm(parts[1])), parts[3].strip()
        if subject and predicate and object_:
            out.append({"subject": subject, "predicate": predicate,
                        "object": object_, "object_key": norm(object_)})
    return out


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sample", nargs="?", type=int, default=0)
    ap.add_argument("chunks", nargs="?", type=int, default=40)
    ap.add_argument("--model", default=None, type=model_ids.option("--model"),
                    help="the extractor: local:<id>, or hosted by opt-in as openai:<dated snapshot>; unset, "
                         "$MEMORY_BENCH_LOCAL_MODEL or a refusal")
    ap.add_argument("--instruction", default="/tmp/lru2/instruction2.txt")
    ap.add_argument("--out", default=None, help="default /tmp/lru2/claimgraph2_<sample>.json")
    args = ap.parse_args()
    model_ids.resolve_args(args, model="--model")
    instruction = open(args.instruction).read()
    client = model_ids.client(args.model, timeout=180, max_retries=0)

    samples = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
    sample = samples[args.sample]
    tok = tiktoken.get_encoding("o200k_base")  # gpt-4o-mini's encoding, as before
    tokens = tok.encode(sample["context"])
    chunks = [tok.decode(tokens[i:i + 1000]) for i in range(0, len(tokens), 900)][:args.chunks]
    print(f"sample {args.sample}: {len(chunks)} chunks, {len(sample['questions'])} questions")

    triples = []
    with ThreadPoolExecutor(max_workers=6) as pool:
        for i, facts in enumerate(pool.map(lambda c: extract(client, args.model, instruction, c), chunks)):
            triples.extend(facts)
            print(f"  chunk {i}: {len(facts)} claims", flush=True)

    out = {
        "sample": args.sample,
        "models": model_ids.provenance(),
        "triples": triples,
        "questions": sample["questions"],
        "answers": sample["answers"],
    }
    path = args.out or f"/tmp/lru2/claimgraph2_{args.sample}.json"
    json.dump(out, open(path, "w"), indent=1)
    print(f"\n{len(triples)} claims -> {path}")


if __name__ == "__main__":
    main()
