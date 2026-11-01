"""Extracts a real claim graph from the conflict-resolution sample, triples and all.

The centrality experiment needs a graph with the shape our pipeline actually produces — a claim
graph whose objects are values and whose subjects are entities — not a hand-built fixture that
would agree with whatever hypothesis built it.
"""

import json
import os
import re
import sys
from concurrent.futures import ThreadPoolExecutor

import requests
import tiktoken
from datasets import load_dataset

INSTRUCTION = open("/tmp/lru2/instruction2.txt").read()
KEY = os.environ["OPENAI_API_KEY"]
SAMPLE = int(sys.argv[1]) if len(sys.argv) > 1 else 0
CHUNKS = int(sys.argv[2]) if len(sys.argv) > 2 else 40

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


def extract(chunk):
    try:
        r = requests.post(
            "https://api.openai.com/v1/chat/completions",
            headers={"Authorization": f"Bearer {KEY}"},
            json={"model": "gpt-4o-mini-2024-07-18", "temperature": 0.0,
                  "messages": [{"role": "system", "content": INSTRUCTION},
                               {"role": "user", "content": chunk}]},
            timeout=180)
        r.raise_for_status()
        content = r.json()["choices"][0]["message"]["content"]
    except Exception as exc:
        print(f"  chunk failed: {exc}", flush=True)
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


samples = list(load_dataset("ai-hyz/MemoryAgentBench", split="Conflict_Resolution"))
sample = samples[SAMPLE]
tok = tiktoken.encoding_for_model("gpt-4o-mini")
tokens = tok.encode(sample["context"])
chunks = [tok.decode(tokens[i:i + 1000]) for i in range(0, len(tokens), 900)][:CHUNKS]
print(f"sample {SAMPLE}: {len(chunks)} chunks, {len(sample['questions'])} questions")

triples = []
with ThreadPoolExecutor(max_workers=6) as pool:
    for i, facts in enumerate(pool.map(extract, chunks)):
        triples.extend(facts)
        print(f"  chunk {i}: {len(facts)} claims", flush=True)

out = {
    "sample": SAMPLE,
    "triples": triples,
    "questions": sample["questions"],
    "answers": sample["answers"],
}
path = f"/tmp/lru2/claimgraph2_{SAMPLE}.json"
json.dump(out, open(path, "w"), indent=1)
print(f"\n{len(triples)} claims -> {path}")
