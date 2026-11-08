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
import home_paths
import server_auth
from datasets import load_dataset


def normalise(value: str) -> str:
    """Lowercase, strip punctuation, collapse whitespace — the scorer's notion of equality.

    Deliberately the same shape as SubEM's comparison. A stricter rule here would under-count
    false positives, which is the direction that flatters us.
    """
    return re.sub(r"\s+", " ", re.sub(r"[^\w\s]", " ", value.lower())).strip()


def gold_values(sample) -> set[str]:
    """Every answer the benchmark considers correct for this haystack.

    Used only for the LOOSE bound; see gold_by_question for the one that is tied to a subject.
    """
    values = set()
    for answer in sample["answers"]:
        for piece in answer if isinstance(answer, list) else [answer]:
            text = normalise(str(piece))
            if text:
                values.add(text)
    return values


def gold_by_question(sample) -> list[tuple[str, set[str]]]:
    """(normalised question, its gold values) so a match can be tied to what was asked.

    The loose check — "is this retired object anywhere in the sample's gold answers?" — over-counts
    badly on this benchmark, and the direction is against us in a way that would be easy to report
    without noticing. FactConsolidation is *built* from values that legitimately supersede each
    other, and the gold pool is shared across ~100 questions about different subjects. So a value
    that was correctly retired for one subject scores as a false positive the moment it happens to
    be the answer to some unrelated question.

    Tying each gold value to its own question, and requiring the question to actually mention the
    subject whose claim was bounded, removes that. It is still not perfect — a question can name a
    subject without asking about the bounded predicate — so the tied number is reported as a
    bound too, just a much tighter one.
    """
    pairs = []
    for question, answer in zip(sample["questions"], sample["answers"]):
        values = {normalise(str(p)) for p in (answer if isinstance(answer, list) else [answer])}
        pairs.append((normalise(str(question)), {v for v in values if v}))
    return pairs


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
    parser.add_argument("--types", default="semantic,entity,episodic",
                        help="memory types to try when resolving a superseded record, in order. "
                             "Claims land in `semantic`; the others are tried so a store that "
                             "files them elsewhere does not silently produce an empty denominator.")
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
    by_question = []
    for sample in samples:
        gold |= gold_values(sample)
        by_question += gold_by_question(sample)
    print(f"{len(samples)} sample(s), {len(gold)} distinct gold values, "
          f"{len(by_question)} questions")

    entries = read_journal(args.journal)
    superseded = [e for e in entries if e.get("outcome") == "SUPERSEDED"]
    print(f"journal: {len(entries)} entries, {len(superseded)} supersessions")
    if not superseded:
        print("\nNo supersessions in the journal. That is a MEASUREMENT FAILURE, not a rate of "
              "zero: adjudication never fired, so this run says nothing about how often it is "
              "wrong. Check that supersede=true and that ingestion actually ran.")
        return 1

    loose, tied, unresolvable = [], [], []
    by_predicate = Counter()
    session = requests.Session()
    session.headers.update(server_auth.headers())  # the API token (#187)
    for entry in superseded:
        other = entry.get("otherId")
        if not other:
            unresolvable.append({**entry, "why": "no otherId"})
            continue
        # The GET reads as a user, in that user's own segment (#175), so it must name the segment
        # the journal recorded: `scope` is the segment key, tenant and subject joined by U+001F.
        tenant, _, user = (entry.get("scope") or "").partition("\x1f")
        if not tenant or not user:
            unresolvable.append({**entry, "why": "journal scope is not tenant\\x1fuser"})
            continue
        # The GET is typed, and the type is not guessable: claims are stored as `semantic`, and
        # asking for a type the server does not know returns 400 while asking for a known-but-wrong
        # one returns 404. An earlier version of this script hardcoded `fact`, made 117 requests,
        # got 117 * HTTP 400, and reported "checked 0". That it reported zero CHECKED rather than
        # zero FALSE POSITIVES is the only reason the mistake did not become another unreproducible
        # rate of zero. Types are tried in order and the record is whichever one answers.
        record = None
        why = None
        for kind in args.types.split(","):
            try:
                response = session.get(
                    f"{args.base_url}/api/v1/memories/{kind.strip()}/{other}",
                    params={"userId": user, "namespace": tenant}, timeout=30)
            except requests.RequestException as error:
                why = str(error)
                continue
            if response.status_code == 200:
                record = response.json().get("data", {})
                break
            why = f"HTTP {response.status_code} on type={kind.strip()}"
        if record is None:
            unresolvable.append({**entry, "why": why or "no type answered"})
            continue

        retired = normalise(str(record.get("metadata", {}).get("object")
                                or record.get("content", "")))
        if not retired:
            unresolvable.append({**entry, "why": "no object recoverable"})
            continue

        def hits(values):
            return any(g and (g == retired or (len(g) > 3 and g in retired)) for g in values)

        # LOOSE: the retired value appears anywhere in this sample's gold answers. Reported as an
        # upper bound only, because the gold pool is shared across questions about other subjects.
        if hits(gold):
            loose.append({**entry, "retired": retired})

        # TIED: the retired value is the gold answer to a question that actually names the subject
        # whose claim we bounded. `subject` arrives hyphenated from the extractor, so it is
        # de-hyphenated before matching the question's prose.
        subject = normalise((entry.get("subject") or "").replace("-", " "))
        if subject and any(
                subject in question and hits(values) for question, values in by_question):
            tied.append({**entry, "retired": retired, "subject": subject})
            by_predicate[entry.get("predicate") or "?"] += 1

    checked = len(superseded) - len(unresolvable)
    pct = lambda n: f"  ({100.0 * n / checked:.2f}% of checked)" if checked else ""
    print(f"\nsupersessions      {len(superseded)}")
    print(f"checked            {checked}")
    print(f"unresolvable       {len(unresolvable)}")
    print(f"FALSE POS (loose)  {len(loose)}{pct(len(loose))}")
    print(f"FALSE POS (tied)   {len(tied)}{pct(len(tied))}")
    print("\nloose = retired value appears anywhere in this sample's gold pool. It OVER-COUNTS:")
    print("the pool is shared across questions about other subjects, and this benchmark is built")
    print("from values that legitimately supersede one another. Quote the tied number.")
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
            "false_positives_loose": loose,
            "false_positives_tied": tied,
            "by_predicate": dict(by_predicate),
        }, indent=2))
        print(f"\nsaved: {home_paths.display(args.out)}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
