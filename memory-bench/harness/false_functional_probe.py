#!/usr/bin/env python3
"""How often does adjudication retire a value that is still correct?

This is the operational risk in the design, and it is the one this project has talked about
more than it has measured. Declaring a predicate functional bounds a competing value *at write
time*, where no retriever can recover it. If the declaration is wrong -- `employer` for someone
with two jobs -- the store now confidently holds a false negative and nothing downstream can
tell.

WHY THIS SCRIPT EXISTS RATHER THAN AN ANALYSIS IN A SHELL
---------------------------------------------------------
A previous closure of this question reported "0 of 239 supersessions retired a value that is
still a gold answer". That number came from poking a live server and was never persisted; the
run that survived on disk is an ordinary scoring run containing no supersession records, and
there is no history endpoint to re-derive them from. Under this project's own rule -- the
configuration recorded beside the result, or the result is not reproducible -- it was never
closed, and it has been withdrawn. This script is the reproducible replacement.

HOW IT MEASURES
---------------
The admission journal is the only artifact that records what was retired and why, so the server
must be started with `--memory.server.audit.journal=<path>`. Every SUPERSEDED entry names the
incumbent it bounded (`otherId`); this fetches that record and recovers the object it asserted.

Only SUPERSEDED is counted, and the choice is not arbitrary. In the journal's own terms
SUPERSEDED is "stored, and an earlier claim about the same subject and relation was bounded" --
`recordId` is the incoming claim, `otherId` the incumbent it displaced. RETIRED is the
lifecycle outcome (TTL expiry, relevance forgetting, explicit retraction) and has nothing to do
with a functional declaration being wrong, so counting it would inflate the denominator with
events this question is not about. SUPERSESSION_REFUSED is adjudication declining to fire and
is by construction never a false positive.
A retirement is a FALSE POSITIVE when the object it bounded is still a gold answer for one of
the sample's questions -- i.e. the benchmark says that value is current and we discarded it.

Reported as three numbers, not one:

  supersessions            how many times adjudication fired at all
  false positives          how many retired an object that is still a gold answer
  unresolvable             how many could not be checked (record gone, object not parseable)

The third is reported because silently dropping it would make the rate look better than the
evidence supports.

A CONFIGURATION CAVEAT, STATED RATHER THAN BURIED
-------------------------------------------------
The journal is off in every headline run in EVIDENCE.md. Enabling it is a real configuration
difference: this arm writes a line to disk per admission decision. It does not change any
scoring path, but the run is not byte-identical to the headline configuration and must not be
quoted as though it were.

  python false_functional_probe.py --journal /tmp/journal.jsonl --sources mh_6k
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from collections import Counter
from pathlib import Path

import requests
from datasets import load_dataset


def normalise(value: str) -> str:
    """Lowercase, strip punctuation, collapse whitespace — the scorer's notion of equality.

    Deliberately the same shape as SubEM's comparison. A stricter rule here would under-count
    false positives, which is the direction that flatters us.
    """
    return re.sub(r"\s+", " ", re.sub(r"[^\w\s]", " ", value.lower())).strip()


def gold_values(sample) -> set[str]:
    """Every answer the benchmark considers correct for this haystack."""
    values = set()
    for answer in sample["answers"]:
        for piece in answer if isinstance(answer, list) else [answer]:
            text = normalise(str(piece))
            if text:
                values.add(text)
    return values


def read_journal(path: Path) -> list[dict]:
    """Parse the journal, skipping blank lines but never skipping a malformed one silently."""
    entries, malformed = [], 0
    for line in path.read_text().splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            entries.append(json.loads(line))
        except json.JSONDecodeError:
            malformed += 1
    if malformed:
        print(f"WARNING: {malformed} journal lines did not parse and are excluded", flush=True)
    return entries


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--journal", required=True, type=Path,
                        help="the file the server was started with")
    parser.add_argument("--base-url", default="http://localhost:8080")
    parser.add_argument("--competency", default="Conflict_Resolution")
    parser.add_argument("--sources", default="mh_6k")
    parser.add_argument("--out", type=Path, default=None)
    args = parser.parse_args()

    if not args.journal.exists():
        print(f"FATAL: {args.journal} does not exist. The server must be started with "
              f"--memory.server.audit.journal={args.journal} BEFORE ingesting, or there is "
              f"nothing to measure.", file=sys.stderr)
        return 2

    wanted = [s.strip() for s in args.sources.split(",") if s.strip()]
    samples = [s for s in load_dataset("ai-hyz/MemoryAgentBench", split=args.competency)
               if any(w in s["metadata"]["source"] for w in wanted)]
    if not samples:
        print(f"FATAL: no sample matched {wanted}", file=sys.stderr)
        return 2

    gold = set()
    for sample in samples:
        gold |= gold_values(sample)
    print(f"{len(samples)} sample(s), {len(gold)} distinct gold values")

    entries = read_journal(args.journal)
    superseded = [e for e in entries if e.get("outcome") == "SUPERSEDED"]
    print(f"journal: {len(entries)} entries, {len(superseded)} supersessions")
    if not superseded:
        print("\nNo supersessions in the journal. That is a MEASUREMENT FAILURE, not a rate of "
              "zero: adjudication never fired, so this run says nothing about how often it is "
              "wrong. Check that supersede=true and that ingestion actually ran.")
        return 1

    false_positives, unresolvable = [], []
    by_predicate = Counter()
    session = requests.Session()
    for entry in superseded:
        other = entry.get("otherId")
        if not other:
            unresolvable.append({**entry, "why": "no otherId"})
            continue
        try:
            response = session.get(f"{args.base_url}/api/v1/memories/fact/{other}", timeout=30)
            if response.status_code != 200:
                unresolvable.append({**entry, "why": f"HTTP {response.status_code}"})
                continue
            record = response.json().get("data", {})
        except requests.RequestException as error:
            unresolvable.append({**entry, "why": str(error)})
            continue

        retired = normalise(str(record.get("metadata", {}).get("object")
                                or record.get("content", "")))
        if not retired:
            unresolvable.append({**entry, "why": "no object recoverable"})
            continue
        # A false positive: the benchmark still considers the bounded value correct.
        if any(g and (g == retired or (len(g) > 3 and g in retired)) for g in gold):
            false_positives.append({**entry, "retired": retired})
            by_predicate[entry.get("predicate") or "?"] += 1

    checked = len(superseded) - len(unresolvable)
    print(f"\nsupersessions   {len(superseded)}")
    print(f"checked         {checked}")
    print(f"unresolvable    {len(unresolvable)}")
    print(f"FALSE POSITIVE  {len(false_positives)}"
          + (f"  ({100.0 * len(false_positives) / checked:.2f}% of checked)" if checked else ""))
    if by_predicate:
        print("\nby predicate:")
        for predicate, count in by_predicate.most_common(15):
            print(f"  {predicate:28s} {count}")
    if unresolvable:
        print(f"\nunresolvable reasons: {Counter(u['why'] for u in unresolvable).most_common(5)}")
        print("These are NOT counted as clean. A rate quoted without them is overstated.")

    if args.out:
        args.out.write_text(json.dumps({
            "sources": wanted,
            "journal": str(args.journal),
            "supersessions": len(superseded),
            "checked": checked,
            "unresolvable": unresolvable,
            "false_positives": false_positives,
            "by_predicate": dict(by_predicate),
        }, indent=2))
        print(f"\nsaved: {args.out}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
