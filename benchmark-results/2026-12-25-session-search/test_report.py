import copy
import gzip
import json
from pathlib import Path
import tempfile
import unittest
from summarize import summarize


class ReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        fixture = json.loads(Path(__file__).with_name("preflight-input.json").read_text())
        self.manifest = {"pins": {}, "corpora": fixture["corpora"], "excluded": []}
        self.rows = []
        for c in fixture["corpora"]:
            for q in c["queries"]:
                for key, hits in q["expected"].items():
                    mode, arm = key.split("/")
                    self.rows.append(dict(dataset=c["dataset"], corpus=c["id"], query=q["id"], mode=mode, arm=arm, hits=hits))
        (self.root / "receipt.json").write_text(json.dumps({"kind": "preflight", "status": "complete"}))
        self.write()

    def write(self):
        (self.root / "manifest.json").write_text(json.dumps(self.manifest))
        (self.root / "rankings.jsonl").write_text("".join(json.dumps(r) + "\n" for r in self.rows))

    def test_known_metrics(self):
        result = summarize(self.root)
        self.assertEqual(result["queries"], 2)
        self.assertEqual(result["rankings"], 12)
        cells = {(c["mode"], c["arm"]): c for c in result["cells"]}
        self.assertEqual(cells[("ANY", "keyword")]["recall10"], 0)
        self.assertEqual(cells[("ANY", "hybrid-0.5")]["mrr10"], round(1/3, 9))
        self.assertEqual(cells[("ALL", "hybrid-0.5")]["mrr10"], 0.5)

    def test_missing_and_duplicate_rows_are_refused(self):
        original = copy.deepcopy(self.rows)
        for rows in (original[:-1], original + [original[0]]):
            self.rows = rows; self.write()
            with self.assertRaises(ValueError): summarize(self.root)

    def test_unknown_hit_and_changed_prefix_are_refused(self):
        original = copy.deepcopy(self.rows)
        for hits in (["unknown"], list(reversed(original[1]["hits"]))):
            self.rows = copy.deepcopy(original); self.rows[1]["hits"] = hits; self.write()
            with self.assertRaises(ValueError): summarize(self.root)

    def test_incomplete_receipt_is_refused(self):
        (self.root / "receipt.json").write_text(json.dumps({"kind": "preflight"}))
        with self.assertRaises(ValueError): summarize(self.root)

    def test_compressed_evidence_has_identical_metrics(self):
        expected = summarize(self.root)
        for name in ("manifest.json", "rankings.jsonl"):
            path = self.root / name
            path.with_suffix(path.suffix + ".gz").write_bytes(gzip.compress(path.read_bytes(), mtime=0))
            path.unlink()
        self.assertEqual(summarize(self.root), expected)


if __name__ == "__main__":
    unittest.main()
