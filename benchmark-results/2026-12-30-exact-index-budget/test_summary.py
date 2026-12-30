#!/usr/bin/env python3
"""Functional controls for measurement rejection and graph verification, not quality fixtures."""
from pathlib import Path
import tempfile
import unittest

from capture import ARMS, MODEL_SHA, coverage
from summarize import CONTROL_SHA, TOKENIZER, summarize


def valid_rows():
    rows = []
    for arm, (context, budget, cap) in ARMS.items():
        listed = cap or 10000
        paged = 10000 - listed
        rows.append(dict(arm=arm, readerContextTokens=context, indexBudgetTokens=budget,
                         maxEntries=cap, tokenBudgetEnforced=bool(cap), entries=10000, tokens=budget or 659871,
                         oracleTokens=budget or 659871, lines=190 if cap else 10006,
                         bytes=24000 if cap else 1828913, listedRecords=listed, pagedRecords=paged,
                         pageCount=(paged + cap - 1) // cap if cap else 0,
                         corpusSha256="a" * 64, recordFilesSha256="b" * 64,
                         coverageSha256="b" * 64, indexSha256="c" * 64 if cap else CONTROL_SHA,
                         oracleIdsSha256="d" * 64, artifactSha256=MODEL_SHA, tokenizer=TOKENIZER,
                         maxHeapBytes=4 * 1024**3, selector="MOST_RECENT" if cap else "BY_ID"))
    return rows


class SummaryTest(unittest.TestCase):
    def test_boundary_fits_and_control_is_not_qualified(self):
        arms = summarize(valid_rows())["arms"]
        self.assertIsNone(arms[0]["fitsDeclaredBudgetAndCeilings"])
        self.assertTrue(all(r["fitsDeclaredBudgetAndCeilings"] for r in arms[1:]))

    def test_over_budget_is_retained_as_failure_not_rejected(self):
        for key, value in (("tokens", 4001), ("lines", 201), ("bytes", 25001)):
            with self.subTest(key=key):
                rows = valid_rows()
                rows[1][key] = value
                rows[1]["oracleTokens"] = rows[1]["tokens"]
                self.assertFalse(summarize(rows)["arms"][1]["fitsDeclaredBudgetAndCeilings"])

    def test_invalid_evidence_is_rejected(self):
        changes = {"tokenBudgetEnforced": False, "oracleTokens": 3, "maxHeapBytes": 8 * 1024**3, "entries": 9999,
                   "readerContextTokens": 40960, "indexBudgetTokens": 5000, "maxEntries": 61,
                   "listedRecords": 61, "pagedRecords": 9999, "pageCount": 0,
                   "selector": "BY_ID", "coverageSha256": "a" * 64,
                   "corpusSha256": "f" * 64, "oracleIdsSha256": "missing",
                   "artifactSha256": "0" * 64, "tokenizer": "different"}
        for key, value in changes.items():
            with self.subTest(key=key):
                rows = valid_rows()
                rows[1][key] = value
                with self.assertRaises(ValueError):
                    summarize(rows)

    def test_missing_repeated_arms_and_changed_control_are_rejected(self):
        for rows in (valid_rows()[:2], [valid_rows()[0]] * 3):
            with self.assertRaises(ValueError):
                summarize(rows)
        rows = valid_rows()
        rows[0]["indexSha256"] = "f" * 64
        with self.assertRaises(ValueError):
            summarize(rows)

    def test_graph_checks_exact_coverage_parent_listing_and_page_links(self):
        files = {
            "index.md": "- [MORE-0](MORE-0.md) - More memories (page 0).\n"
                        "- [MORE-1](MORE-1.md) - More memories (page 1).\n",
            "MEMORY.md": "- [a](a.md) — A\n- [More memories](MORE-0.md) — 2 more\n",
            "MORE-0.md": "- [b](b.md) — B\n[Next page](MORE-1.md)\n",
            "MORE-1.md": "- [c](c.md) — C\n[Previous page](MORE-0.md)\n"}
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name, text in files.items():
                (directory / name).write_text(text)
            self.assertEqual(coverage(directory, {"a.md", "b.md", "c.md"}, 1)["pagedRecords"], 2)
            corruptions = [("index.md", ""), ("MORE-0.md", "- [b](b.md) — B\n"),
                           ("MORE-1.md", files["MORE-1.md"].replace("(c.md)", "(b.md)")),
                           ("MEMORY.md", files["MEMORY.md"].replace("(a.md)", "(missing.md)"))]
            for name, bad in corruptions:
                with self.subTest(name=name):
                    (directory / name).write_text(bad)
                    with self.assertRaises(ValueError):
                        coverage(directory, {"a.md", "b.md", "c.md"}, 1)
                    (directory / name).write_text(files[name])


if __name__ == "__main__":
    unittest.main()
