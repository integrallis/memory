#!/usr/bin/env python3
"""Write pairs.json: every admission-v2 pair the frozen protocol names, by id and text hash.

Usage: python3 select_pairs.py <admission-v2.json>
Reads labels and texts only; no model runs and no admission outcome is observed.
"""
import hashlib
import json
import sys
from pathlib import Path

CORPUS_SHA = "dd1392392e1dba6420c59fd738f8c24b27ba6e87b523d1d934ecd1b9a85e6dee"
DEV_SOURCES = ("paws-wiki-validation", "mquake-cf-3k-v2")
HELDOUT_SOURCES = ("paws-wiki-test", "mquake-cf-3k-v2", "snli-test")


def sha(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def select(corpus):
    pairs = []
    for row in corpus["rows"]:
        incumbent, claim = row.get("incumbent") or "", row.get("claim") or ""
        if not incumbent.strip() or not claim.strip():
            continue
        labels = row["labels"]
        duplicate, contradiction = labels.get("duplicate"), labels.get("contradiction")
        split, source = row["split"], row["source"]
        if split == "dev" and source in DEV_SOURCES and isinstance(duplicate, bool):
            pass
        elif split == "heldout" and source in HELDOUT_SOURCES and (
            isinstance(duplicate, bool) or isinstance(contradiction, bool)
        ):
            pass
        else:
            continue
        pairs.append(
            {
                "id": row["id"],
                "split": split,
                "source": source,
                "rule": row["rule"],
                "duplicate": duplicate,
                "contradiction": contradiction,
                "incumbent_sha256": sha(incumbent),
                "claim_sha256": sha(claim),
            }
        )
    ids = [p["id"] for p in pairs]
    if len(ids) != len(set(ids)):
        raise ValueError("duplicate pair id")
    return sorted(pairs, key=lambda p: (p["split"], p["source"], p["id"]))


def main():
    raw = Path(sys.argv[1]).read_bytes()
    if hashlib.sha256(raw).hexdigest() != CORPUS_SHA:
        raise SystemExit("admission-v2 digest changed")
    pairs = select(json.loads(raw))
    out = Path(__file__).resolve().parent / "pairs.json"
    body = ",\n".join(json.dumps(p, separators=(",", ":")) for p in pairs)
    out.write_text("[\n" + body + "\n]\n", encoding="utf-8")
    counts = {}
    for p in pairs:
        key = (p["split"], p["source"], p["rule"], p["duplicate"], p["contradiction"])
        counts[key] = counts.get(key, 0) + 1
    for key, n in sorted(counts.items(), key=str):
        print(*key, n)


if __name__ == "__main__":
    main()
