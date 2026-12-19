"""Protocol validation tests; these synthetic rows are not measurement evidence."""
import copy
import unittest
from summarize import summarize


class SummaryTest(unittest.TestCase):
    def setUp(self):
        self.metadata = {"source": "fixture", "jvmArgs": []}
        self.rows = [dict(source="fixture", jvmArgs=[], fork=fork, iteration=i,
                          phase="first-use" if i == 0 else "warmup" if i <= 5 else "measured",
                          promptNs=1_000_000, totalNs=2_000_000, exit=0, modelOpens=0,
                          goodbye=True, noErrors=True, storeCreated=True, promptContext=True)
                     for fork in range(1, 4) for i in range(26)]

    def test_exact_ceiling_fails_and_first_use_is_separate(self):
        self.rows[0]["promptNs"] = self.rows[0]["totalNs"] = 3_000_000_000
        self.assertEqual("PASS", summarize(self.rows, self.metadata)["decision"])
        self.rows[-1]["promptNs"] = self.rows[-1]["totalNs"] = 2_000_000_000
        self.assertEqual("FAIL", summarize(self.rows, self.metadata)["decision"])

    def test_rejects_missing_duplicate_and_mislabelled_samples(self):
        bad = [self.rows[:-1], self.rows[:-1] + [self.rows[0]]]
        for field, value in (("phase", "warmup"), ("source", "other"), ("jvmArgs", ["-Xint"]),
                             ("modelOpens", 1), ("exit", 1), ("promptNs", 0),
                             ("totalNs", 1), ("promptContext", False), ("noErrors", False)):
            rows = copy.deepcopy(self.rows)
            rows[-1][field] = value
            bad.append(rows)
        for rows in bad:
            with self.assertRaises(ValueError):
                summarize(rows, self.metadata)


if __name__ == "__main__":
    unittest.main()
