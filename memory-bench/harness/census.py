"""What is actually in each competency, before anything is measured against it.

Every offline experiment on this project so far has been run against exactly one source —
FactConsolidation, inside Conflict_Resolution — and every conclusion drawn from it silently
carries "on templated Wikidata triples" as a premise. The project rule is more than one dataset,
and the first step in obeying it is knowing what the other datasets are: how many samples, drawn
from which underlying corpus, how long, how many questions, and whether the answers are short
spans (which SubEM and F1 can score) or free prose (which they cannot).

This does not measure retrieval. It reads the data and prints its shape, so that an experiment is
chosen for a reason rather than for being the one already wired up.

    python census.py                    # all four competencies
    python census.py Long_Range_Understanding
"""

import re
import statistics
import sys
from collections import Counter

from datasets import load_dataset

SPLITS = [
    "Conflict_Resolution",
    "Accurate_Retrieval",
    "Long_Range_Understanding",
    "Test_Time_Learning",
]


def source_of(sample):
    """The underlying corpus, from metadata if it names one and from the text if it does not."""
    meta = sample.get("metadata")
    if isinstance(meta, dict):
        for field in ("source", "dataset", "task", "subtask", "name", "type"):
            if meta.get(field):
                return str(meta[field])
    if isinstance(meta, str) and meta.strip():
        return meta.strip()[:40]
    return "(unlabelled)"


def answers_of(sample):
    out = []
    for a in sample["answers"]:
        out.append(a[0] if isinstance(a, list) and a else a)
    return [str(a) for a in out]


def report(split):
    data = list(load_dataset("ai-hyz/MemoryAgentBench", split=split))
    print(f"\n=== {split}  ({len(data)} samples) " + "=" * max(0, 44 - len(split)))

    sources = Counter(source_of(s) for s in data)
    for src, n in sources.most_common():
        print(f"    {n:>4} sample(s)  source={src}")

    # Characters rather than tokens: tiktoken would be a dependency for a number that only has to
    # separate "a few pages" from "a whole book". Roughly 4 chars/token for English prose.
    chars = [len(s["context"]) for s in data]
    qs = [len(s["questions"]) for s in data]
    print(f"    context chars : min {min(chars):>9,}  median {int(statistics.median(chars)):>9,}"
          f"  max {max(chars):>9,}   (~{max(chars)//4:,} tokens at the top end)")
    print(f"    questions     : min {min(qs):>9}  median {int(statistics.median(qs)):>9}"
          f"  max {max(qs):>9}   total {sum(qs):,}")

    all_answers = [a for s in data for a in answers_of(s)]
    words = [len(a.split()) for a in all_answers]
    short = sum(1 for w in words if w <= 5)
    print(f"    answers       : median {int(statistics.median(words))} words, "
          f"{short/len(words):.0%} are 5 words or fewer")
    if short / len(words) < 0.8:
        print("      ^ mostly prose. SubEM and F1 are the WRONG metrics here; this split needs a")
        print("        judge, and any number reported without one is measuring string overlap.")

    # Does the context carry an explicit ordering the way FactConsolidation's numbering does? That
    # numbering is what makes exact ground truth possible there, and its absence elsewhere is the
    # single biggest reason an experiment does not transfer.
    numbered = sum(1 for s in data if len(re.findall(r"(?m)^\s*\d+\.\s", s["context"])) > 20)
    print(f"    numbered statements in {numbered}/{len(data)} contexts"
          + ("  <- exact ground truth is possible" if numbered else
             "  <- no ordering in the text; recency must come from ingestion order alone"))

    s0 = data[0]
    print(f"    first sample, first 2 questions:")
    for q, a in list(zip(s0["questions"], answers_of(s0)))[:2]:
        print(f"      Q {q[:96]}")
        print(f"      A {a[:96]!r}")


if __name__ == "__main__":
    for split in (sys.argv[1:] or SPLITS):
        report(split)
