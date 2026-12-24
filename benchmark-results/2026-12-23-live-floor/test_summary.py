"""Bad evidence must not produce a qualification report."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest
import xml.etree.ElementTree as ET

from summarize import ROOT, summarize


class EvidenceTest(unittest.TestCase):
    def test_retained_evidence(self):
        self.assertEqual((ROOT / "results.md").read_text(), summarize())

    def test_rejects_invalid_evidence(self):
        mutations = [
            ("live-full.json", "status", "failed"),
            ("live-full.json", "stage", "erasure"),
            ("live-full.json", "cleanupRemainingObjects", 1),
            ("live-incremental.json", "prefix", "memory-floor-it/stale/incremental/"),
            ("live-full.json", "matchedFileHashes", {}),
            ("live-full.json", "beforeErasure", {"erased": False, "kept": True}),
            ("live-full.json", "afterPurge", {"erased": True, "kept": True}),
            ("live-full.json", "afterPurge", {"erased": False, "kept": False}),
            ("live-control.json", "remainingObjects", 1),
            ("live-control.json", "sourceCommit", "wrong"),
            ("live-control.json", "timedOut", True),
        ]
        for filename, field, value in mutations:
            with self.subTest(filename=filename, field=field, value=value), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp) / "record"
                shutil.copytree(ROOT, root)
                path = root / "raw" / filename
                data = json.loads(path.read_text())
                data[field] = value
                path.write_text(json.dumps(data))
                with self.assertRaises(ValueError):
                    summarize(root)

    def test_rejects_missing_arm_and_skipped_execution(self):
        for mutation in ("missing", "skipped"):
            with self.subTest(mutation=mutation), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp) / "record"
                shutil.copytree(ROOT, root)
                if mutation == "missing":
                    (root / "raw/live-incremental.json").unlink()
                else:
                    path = root / "raw/live-junit.xml"
                    xml = ET.parse(path)
                    xml.getroot().set("skipped", "1")
                    xml.write(path)
                with self.assertRaises((ValueError, FileNotFoundError)):
                    summarize(root)


if __name__ == "__main__":
    unittest.main()
