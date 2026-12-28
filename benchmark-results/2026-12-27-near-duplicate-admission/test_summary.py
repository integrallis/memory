import copy
import json
import unittest
from summarize import ROOT, derive


class SummaryEvidenceTest(unittest.TestCase):
    def setUp(self):
        self.sample_bytes = (ROOT / "sample.json").read_bytes()
        self.sample = json.loads(self.sample_bytes)
        self.rows = [json.loads(line) for line in (ROOT / "raw/observations.jsonl").read_text().splitlines()]

    def result(self, rows=None):
        return derive(self.rows if rows is None else rows, self.sample, self.sample_bytes)

    def test_complete_run_keeps_all_denominators_and_separate_synthetic_examples(self):
        result = self.result()
        self.assertEqual(8, len(result["strata"]))
        self.assertEqual(256, sum(r["n"] for r in result["strata"]))
        self.assertEqual(2, len(result["synthetic_example_excluded_from_rates"]))

    def test_partial_run_is_not_a_smaller_success(self):
        with self.assertRaisesRegex(ValueError, "incomplete"):
            self.result(self.rows[:-1])

    def test_duplicate_cannot_replace_missing_pair(self):
        rows = copy.deepcopy(self.rows)
        positions = [i for i, r in enumerate(rows) if r["kind"] == "observation"]
        rows[positions[1]] = rows[positions[0]]
        with self.assertRaisesRegex(ValueError, "duplicate observation"):
            self.result(rows)

    def test_changed_label_text_and_arm_are_refused(self):
        for field, value, error in [("contradiction", "false", "changed label"),
                                    ("claimSha256", "0" * 64, "changed text"),
                                    ("threshold", 0.70, "unregistered arm")]:
            with self.subTest(field=field):
                rows = copy.deepcopy(self.rows)
                next(r for r in rows if r["kind"] == "observation")[field] = value
                with self.assertRaisesRegex(ValueError, error):
                    self.result(rows)

    def test_missing_native_artifact_is_not_qualified(self):
        rows = copy.deepcopy(self.rows)
        del next(r for r in rows if r["kind"] == "runtime-artifacts")["sha256"]["backend-native-0.5.27.jar"]
        with self.assertRaisesRegex(ValueError, "runtime artifact"):
            self.result(rows)


if __name__ == "__main__":
    unittest.main()
