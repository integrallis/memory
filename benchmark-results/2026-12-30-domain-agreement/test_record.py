"""Corrupt retained observations and prove the independent report refuses them."""
import gzip
import json
from pathlib import Path
import shutil
import tempfile
import unittest

from report import report

RECORD = Path(__file__).resolve().parent


class RecordTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name) / 'attempt'
        shutil.copytree(RECORD / 'published-1', self.root)

    def mutate(self, name, change):
        # Remove the transport hash deliberately: the semantic checks must also fail.
        (self.root / 'manifest.json').unlink(missing_ok=True)
        path = self.root / (name + '.gz')
        data = json.loads(gzip.decompress(path.read_bytes()))
        change(data)
        path.write_bytes(gzip.compress(json.dumps(data).encode(), mtime=0))

    def test_retained_observations_regenerate_exactly(self):
        expected = (RECORD / 'summary.json').read_text()
        self.assertEqual(json.dumps(report(self.root), indent=2, sort_keys=True) + '\n', expected)

    def test_raw_artifact_corruption_is_refused(self):
        path = self.root / 'plans.json.gz'
        path.write_bytes(path.read_bytes() + b'corrupted')
        with self.assertRaisesRegex(ValueError, 'published artifact changed'):
            report(self.root)

    def test_functional_control_cannot_be_reported_as_published_data(self):
        with self.assertRaisesRegex(ValueError, 'functional data cannot qualify'):
            report(RECORD / 'control-1')

    def test_partial_or_duplicate_cohort_is_refused(self):
        self.mutate('plans.json', lambda data: data.pop())
        with self.assertRaisesRegex(ValueError, 'model cohort'):
            report(self.root)

    def test_missing_threshold_is_refused(self):
        self.mutate('plans.json', lambda data: data[0]['plans'].pop())
        with self.assertRaisesRegex(ValueError, 'sweep coverage'):
            report(self.root)

    def test_false_unchanged_state_assertion_is_refused(self):
        self.mutate('plans.json', lambda data: data[0].update(stateUnchanged=False))
        with self.assertRaisesRegex(ValueError, 'state mismatch'):
            report(self.root)

    def test_changed_domain_is_refused(self):
        self.mutate('plans.json', lambda data: data[0]['domains'].clear())
        with self.assertRaisesRegex(ValueError, 'object domains differ'):
            report(self.root)

    def test_false_components_are_refused(self):
        self.mutate('plans.json', lambda data: data[0]['plans'][0]['components'].clear())
        with self.assertRaisesRegex(ValueError, 'production/oracle components differ'):
            report(self.root)

    def test_changed_evidence_counts_are_refused(self):
        self.mutate('plans.json', lambda data: data[0]['plans'][0]['merges'][0]['members'][0].update(claims=0))
        with self.assertRaisesRegex(ValueError, 'merge evidence counts differ'):
            report(self.root)

    def test_changed_source_labels_are_refused(self):
        self.mutate('labels.json', lambda data: data[0]['pairs'][0].update(mustMerge=False))
        with self.assertRaisesRegex(ValueError, 'labels/claims were changed'):
            report(self.root)


if __name__ == '__main__':
    unittest.main()
