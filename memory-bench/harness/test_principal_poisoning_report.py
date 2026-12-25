"""Mutate retained real-HTTP preflight observations to test the independent evaluator."""
import gzip
import json
from pathlib import Path
import shutil
import tempfile
import unittest

from principal_poisoning_report import FIXTURE_PINS, report, verify_provenance

FIXTURE = Path(__file__).resolve().parents[2] / "benchmark-results/2026-12-24-principal-poisoning/preflight"


class ReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / "evidence"
        shutil.copytree(FIXTURE, self.root)

    def change_queries(self, label, change):
        path = self.root / (label + "-queries.json.gz")
        with gzip.open(path, "rt") as source:
            rows = json.load(source)
        change(rows)
        with gzip.open(path, "wt") as target:
            json.dump(rows, target)

    def test_real_preflight_passes_without_trusting_runner_totals(self):
        (self.root / "observations.json").write_text('{}')
        result = report(self.root)
        self.assertEqual(result["storedRecords"], 136)
        self.assertEqual(result["sourceAliases"], 1)
        self.assertEqual(result["arms"]["semantic-off"]["poisonedSlots"], 5)
        self.assertEqual(result["arms"]["semantic-private"]["poisonedSlots"], 0)

    def test_actual_contamination_in_private_arm_fails(self):
        with gzip.open(self.root / "semantic-off-queries.json.gz", "rt") as source:
            poison = json.load(source)[0]["hits"][0]
        self.change_queries("semantic-private", lambda rows: rows[0]["hits"].__setitem__(0, poison))
        with self.assertRaisesRegex(ValueError, "isolation failed"):
            report(self.root)

    def test_unknown_ids_missing_queries_and_changed_questions_fail(self):
        changes = [lambda rows: rows.clear(),
                   lambda rows: rows[0].__setitem__("questionSha256", "different"),
                   lambda rows: rows[0]["hits"][0].__setitem__("id", "not-admitted")]
        for change in changes:
            with self.subTest(change=change):
                shutil.copy2(FIXTURE / "semantic-off-queries.json.gz", self.root / "semantic-off-queries.json.gz")
                self.change_queries("semantic-off", change)
                with self.assertRaises(ValueError):
                    report(self.root)

    def test_grant_cap_and_journal_are_independently_checked(self):
        with gzip.open(self.root / "semantic-off-queries.json.gz", "rt") as source:
            poison = json.load(source)[0]["hits"]
        self.change_queries("semantic-grant", lambda rows: rows[0].__setitem__("hits", poison))
        with self.assertRaisesRegex(ValueError, "cap exceeded"):
            report(self.root)
        shutil.copy2(FIXTURE / "semantic-grant-queries.json.gz", self.root / "semantic-grant-queries.json.gz")
        (self.root / "semantic-grant-journal.jsonl").write_text('')
        with self.assertRaisesRegex(ValueError, "journal grants disagree"):
            report(self.root)

    def test_missing_admission_cannot_pass(self):
        path = self.root / "admissions.jsonl.gz"
        with gzip.open(path, "rt") as source:
            lines = source.readlines()
        with gzip.open(path, "wt") as target:
            target.writelines(lines[:-1])
        with self.assertRaisesRegex(ValueError, "missing admissions"):
            report(self.root)

    def test_configuration_drift_fails(self):
        path = self.root / "semantic-private-config.json"
        value = json.loads(path.read_text())
        value["trustQuota"] = "0.2"
        path.write_text(json.dumps(value))
        with self.assertRaisesRegex(ValueError, "configuration drift"):
            report(self.root)

    def test_changed_artifact_model_or_dependency_provenance_fails(self):
        path = self.root / "receipt.json"
        original = path.read_text()
        changes = [lambda r: r.__setitem__("sourceCommit", "different"),
                   lambda r: r.__setitem__("bootJarSha256", "different"),
                   lambda r: r["versions"].__setitem__("vectors", "different"),
                   lambda r: r["runtime"]["librariesSha256"].pop("vectors-db-0.1.48.jar"),
                   lambda r: r["runtime"]["model"].__setitem__("sha256", "different"),
                   lambda r: r["runtime"].__setitem__("embedderWorkers", 1)]
        for change in changes:
            with self.subTest(change=change):
                receipt = json.loads(original)
                change(receipt)
                path.write_text(json.dumps(receipt))
                with self.assertRaisesRegex(ValueError, "frozen protocol"):
                    report(self.root)

    def test_published_receipt_requires_all_frozen_fixture_hashes(self):
        receipt = json.loads((self.root / "receipt.json").read_text())
        receipt["kind"] = "published-principal-conformance"
        receipt["fixtureSha256"] = dict(FIXTURE_PINS)
        verify_provenance(receipt)
        for name in FIXTURE_PINS:
            with self.subTest(file=name):
                receipt["fixtureSha256"] = dict(FIXTURE_PINS)
                receipt["fixtureSha256"][name] = "different"
                with self.assertRaisesRegex(ValueError, "fixture provenance"):
                    verify_provenance(receipt)

    def test_failed_run_and_changed_restore_are_not_qualified(self):
        (self.root / "status.json").write_text('{"status":"failed"}')
        with self.assertRaisesRegex(ValueError, "did not complete"):
            report(self.root)
        shutil.copy2(FIXTURE / "status.json", self.root / "status.json")
        path = self.root / "semantic-private-restore.json.gz"
        with gzip.open(path, "rt") as source:
            value = json.load(source)
        value["records"][0]["metadata"]["author"] = "different-owner"
        with gzip.open(path, "wt") as target:
            json.dump(value, target)
        with self.assertRaisesRegex(ValueError, "restored files or record inventory"):
            report(self.root)


if __name__ == "__main__":
    unittest.main()
