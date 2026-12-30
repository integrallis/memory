"""Synthetic fixtures exercise report refusal and arithmetic, not retrieval quality."""
import copy
import hashlib
import unittest
import summarize as report


def identity(text):
    return hashlib.sha256(text.encode()).hexdigest()


def fixture():
    sources = sorted(report.DATASETS)
    docs = {s: identity(s) for s in sources}
    metadata = {
        "kind": "start", "sourceCommit": "a" * 40,
        "protocolSha256": report.file_sha(report.HERE / "PROTOCOL.md"),
        "model": report.MODEL, "dimension": 768, "prefixes": "none",
        "cacheSha256": "b" * 64, "documentIds": list(docs.values()),
        "sourceIds": {s: [d] for s, d in docs.items()},
        "datasets": {s: {"sha256": digest} for s, digest in report.DATASETS.items()},
        "settings": report.SETTINGS, "seeds": [1, 2, 3], "k": 5,
        "questionsPerSource": 200, "touch": False, "reranker": "off",
        "recencyLookahead": 9, "runtimeArtifacts": {"jars/test.jar": "c" * 64},
    }
    rows = [metadata]
    for source in sources:
        for q in range(200):
            rows.append({"kind": "question", "source": source, "id": str(q),
                         "textSha256": identity(f"{source}-{q}"), "gold": [docs[source]]})
    for seed in [1, 2, 3]:
        for channel in report.CHANNELS:
            for source in sources:
                for q in range(200):
                    for arm in ["G", "O"]:
                        doc = docs[source] if arm == "O" else docs[sources[(sources.index(source) + 1) % 3]]
                        rows.append({"kind": "observation", "source": source, "id": str(q),
                                     "seed": seed, "channel": channel, "arm": arm, "returned": [doc]})
    rows.append({"kind": "complete", "observations": 10800, "cacheSha256": "b" * 64})
    return rows


class SummaryTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.rows = fixture()

    def test_complete_matrix_is_accepted_and_scores_are_computed_from_ids(self):
        data = report.validate(self.rows)
        stats = report.aggregate(data, bootstrap_samples=50)
        self.assertEqual(stats["decision"], "oracle-headroom")
        for result in stats["results"]:
            self.assertEqual(result["G"]["recall"], 0)
            self.assertEqual(result["O"]["recall"], 1)
            self.assertEqual(result["O"]["mrr"], 1)
            self.assertEqual(result["deltaInterval"], [1, 1])
            self.assertEqual(result["intrusion"], 1)

    def test_missing_duplicate_or_unfinished_observations_fail(self):
        for transform in [lambda r: r[:-1], lambda r: r[:700] + r[701:],
                          lambda r: r[:700] + [r[700]] + r[700:],
                          lambda r: r + [{"kind": "unexpected"}]]:
            with self.subTest(transform=transform):
                with self.assertRaises(ValueError):
                    report.validate(transform(self.rows))

    def test_wrong_arm_membership_and_invalid_return_lists_fail(self):
        for bad in [["f" * 64], [self.rows[0]["documentIds"][0]] * 2,
                    self.rows[0]["documentIds"] * 2]:
            rows = copy.deepcopy(self.rows)
            row = next(r for r in rows if r["kind"] == "observation" and r["arm"] == "O")
            row["returned"] = bad
            with self.assertRaises(ValueError):
                report.validate(rows)
        rows = copy.deepcopy(self.rows)
        row = next(r for r in rows if r["kind"] == "observation" and r["arm"] == "O")
        row["returned"] = [next(d for d in rows[0]["documentIds"] if d not in rows[0]["sourceIds"][row["source"]])]
        with self.assertRaises(ValueError):
            report.validate(rows)

    def test_changed_inputs_configuration_or_cache_fail(self):
        for key, value in [("touch", True), ("dimension", 384), ("model", "other"),
                           ("protocolSha256", "0" * 64), ("seeds", [1, 2]), ("runtimeArtifacts", {})]:
            rows = copy.deepcopy(self.rows)
            rows[0][key] = value
            with self.subTest(key=key), self.assertRaises(ValueError):
                report.validate(rows)
        rows = copy.deepcopy(self.rows)
        rows[-1]["cacheSha256"] = "d" * 64
        with self.assertRaises(ValueError):
            report.validate(rows)

    def test_query_identity_is_namespaced_and_gold_cannot_escape_its_source(self):
        rows = copy.deepcopy(self.rows)
        rows[1]["gold"] = [next(d for d in rows[0]["documentIds"] if d not in rows[0]["sourceIds"][rows[1]["source"]])]
        with self.assertRaises(ValueError):
            report.validate(rows)
        rows = copy.deepcopy(self.rows)
        rows[2]["id"] = rows[1]["id"]
        with self.assertRaises(ValueError):
            report.validate(rows)

    def test_no_intrusion_is_no_data_not_a_null(self):
        rows = copy.deepcopy(self.rows)
        for row in rows:
            if row["kind"] == "observation":
                row["returned"] = rows[0]["sourceIds"][row["source"]]
        stats = report.aggregate(report.validate(rows), bootstrap_samples=20)
        self.assertEqual(stats["decision"], "no-data")

    def test_zero_interval_endpoint_is_not_a_gain(self):
        results = [{"channel": "hybrid", "intrusion": 0.5, "deltaInterval": [0, 0.2]}] * 3
        self.assertEqual(report.decision(results), "null")
        results[0] = {"channel": "hybrid", "intrusion": 0.5, "deltaInterval": [0.01, 0.2]}
        self.assertEqual(report.decision(results), "null")
        results[1] = results[0]
        self.assertEqual(report.decision(results), "oracle-headroom")


if __name__ == "__main__":
    unittest.main()
