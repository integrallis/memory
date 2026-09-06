"""Export one ICL sample as flat JSON so the JVM sweep can read it without a Python bridge.

E51 and E53 are lexical-channel results, and the standing caveat on both is that the semantic
channel may dilute over long records differently. Testing that needs our own embedder, which lives
in the JVM. Rather than couple the two runtimes, the sample is written out once as data.
"""

import argparse
import json

from datasets import load_dataset

from icl_granularity import parse_examples

ap = argparse.ArgumentParser()
ap.add_argument("--source", default="icl_banking77_5900shot_balance")
ap.add_argument("--questions", type=int, default=100)
ap.add_argument("--out", required=True)
args = ap.parse_args()

sample = next(s for s in load_dataset("ai-hyz/MemoryAgentBench", split="Test_Time_Learning")
              if s["metadata"]["source"] == args.source)
examples, skipped = parse_examples(sample["context"])
golds = [str(a[0] if isinstance(a, list) else a) for a in sample["answers"]][: args.questions]
payload = {
    "source": args.source,
    "examples": [{"text": t, "label": l} for t, l in examples],
    "unparsed": skipped,
    "questions": [{"text": q, "gold": g}
                  for q, g in zip(list(sample["questions"])[: args.questions], golds)],
}
with open(args.out, "w") as fh:
    json.dump(payload, fh)
print(f"{args.source}: {len(examples):,} examples ({skipped} unparsed), "
      f"{len(payload['questions'])} questions -> {args.out}")
