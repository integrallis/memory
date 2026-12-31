#!/usr/bin/env python3
"""summarize.py refuses incomplete, inconsistent or relabelled runs."""
import copy
import json
import unittest
from pathlib import Path

import sys

ROOT = Path(__file__).resolve().parent
sys.path.insert(0, str(ROOT))  # python3 -I leaves the script's directory off sys.path

import summarize  # noqa: E402


def load(tier):
    return summarize.load(ROOT / f"raw/observations-{tier}.jsonl")


class Refusals(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.pairs_bytes = (ROOT / "pairs.json").read_bytes()
        cls.pairs = {p["id"]: p for p in json.loads(cls.pairs_bytes)}
        cls.gemma = load("gemma")

    def derive(self, records, pairs=None):
        return summarize.derive(records, pairs or self.pairs, self.pairs_bytes, "gemma")

    def test_the_committed_run_derives(self):
        self.assertIn("devSelection", self.derive(self.gemma))

    def test_incomplete_run(self):
        with self.assertRaises(ValueError):
            self.derive(self.gemma[:-1])

    def test_missing_held_out_row(self):
        rows = [r for r in self.gemma]
        index = next(i for i, r in enumerate(rows) if r["kind"] == "heldout")
        with self.assertRaises(ValueError):
            self.derive(rows[:index] + rows[index + 1:])

    def test_duplicated_held_out_row(self):
        rows = list(self.gemma)
        index = next(i for i, r in enumerate(rows) if r["kind"] == "heldout")
        with self.assertRaises(ValueError):
            self.derive(rows[:index] + [rows[index]] + rows[index:])

    def test_a_changed_bitmap_changes_or_breaks_the_selection(self):
        rows = copy.deepcopy(self.gemma)
        for r in rows:
            if r["kind"] == "dev":
                r["refused"] = [0] * len(r["refused"])
        with self.assertRaises(ValueError):
            self.derive(rows)

    def test_a_refusal_with_the_gate_off(self):
        rows = copy.deepcopy(self.gemma)
        row = next(r for r in rows if r["kind"] == "heldout" and r["arm"] == "exact-hash")
        row["outcome"] = "semantic-refusal"
        with self.assertRaises(ValueError):
            self.derive(rows)

    def test_a_changed_label(self):
        pairs = copy.deepcopy(self.pairs)
        dev = next(p for p in pairs.values() if p["split"] == "dev")
        dev["duplicate"] = not dev["duplicate"]
        with self.assertRaises(ValueError):
            self.derive(self.gemma, pairs)

    def test_changed_pairs_file(self):
        with self.assertRaises(ValueError):
            summarize.derive(self.gemma, self.pairs, self.pairs_bytes + b" ", "gemma")

    def test_a_drifted_default(self):
        with self.assertRaises(ValueError):
            summarize.check_defaults((0.123, 0.456))


if __name__ == "__main__":
    unittest.main()
