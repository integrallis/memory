#!/usr/bin/env python3
"""Every LongMemEval row in benchmark-results/EVIDENCE.md names its split (#78).

LongMemEval ships three haystacks over the same 500 questions: S, M (longer haystacks) and oracle (the
evidence sessions only, a control). A number on one is not a number on
another, so a row that says only "LongMemEval" cannot be read. From #78 on, a row (a table line whose
first cell is an E-number) that mentions LongMemEval names the split: `LongMemEval-S`, `LongMemEval_S`,
`longmemeval_s`, `LongMemEval-M`, or the oracle split (`oracle split`, `longmemeval_oracle`).

Rows written before the rule that name no split are listed in GRANDFATHERED. The list may only shrink:
a listed row that now names its split, or no longer exists, is reported as stale, so the list cannot
outlive what it excuses. Their split is not inferred here; it is read from each row's own record when
the row is next touched.

    python3 check_evidence_splits.py        # exit 1 on a row without its split, or a stale entry
"""

import re
import sys
from pathlib import Path

EVIDENCE = Path(__file__).resolve().parents[2] / "benchmark-results" / "EVIDENCE.md"

ROW = re.compile(r"^\|\s*(E\d+)\s*\|")
MENTION = re.compile(r"longmemeval", re.I)
NAMED_SPLIT = re.compile(r"longmemeval[-_ ]?[sm]\b|longmemeval_oracle|oracle[- ]split", re.I)

# Rows written before #78 that mention LongMemEval without naming its split (2026-12-05).
GRANDFATHERED = frozenset({"E2", "E4", "E6", "E10", "E53", "E54", "E67", "E114", "E116"})


def rows(text):
    """(id, line) for every evidence row; an id repeated (a row continued on a later line) is joined."""
    found = {}
    for line in text.splitlines():
        m = ROW.match(line)
        if m:
            found[m.group(1)] = found.get(m.group(1), "") + line
    return found


def unnamed(text):
    """Ids of rows that mention LongMemEval and name no split."""
    return [rid for rid, line in rows(text).items() if MENTION.search(line) and not NAMED_SPLIT.search(line)]


def violations(text):
    return [rid for rid in unnamed(text) if rid not in GRANDFATHERED]


def stale_grandfathered(text):
    still = set(unnamed(text))
    return sorted(rid for rid in GRANDFATHERED if rid not in still)


def main():
    text = EVIDENCE.read_text(encoding="utf-8")
    bad, stale = violations(text), stale_grandfathered(text)
    for rid in bad:
        print(f"{rid}: mentions LongMemEval without naming its split (S, M or oracle; #78)")
    for rid in stale:
        print(f"{rid}: listed in GRANDFATHERED but now names its split or is gone; remove it from the list")
    if bad or stale:
        return 1
    print(f"ok: every LongMemEval row in {EVIDENCE.name} names its split "
          f"({len(GRANDFATHERED)} rows written before #78 grandfathered)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
