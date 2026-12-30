"""Independent log reconciliation rejects missing calls, changed usage and incomplete cells."""
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from reconcile import reconcile

RAW = Path(__file__).resolve().parent / 'raw/attempt-4'


class ReconciliationTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.raw = Path(self.directory.name)
        shutil.copyfile(RAW / 'reader.log', self.raw / 'reader.log')
        for cell in RAW.iterdir():
            if not cell.is_dir():
                continue
            target = self.raw / cell.name
            target.mkdir()
            shutil.copyfile(cell / 'status.json', target / 'status.json')
            shutil.copytree(cell / 'results', target / 'results')

    def test_retained_cells_match_all_45_completions(self):
        result = reconcile(self.raw)
        self.assertEqual(45, result['total_calls'])
        self.assertEqual(9, len(result['cells']))

    def test_lost_or_duplicated_completion_is_refused(self):
        p = self.raw / 'reader.log'
        original = p.read_text()
        for changed in [original.replace('completion 45:', 'missing completion:'),
                        original + '\n[local-reader] completion 46: 1 prompt + 1 completion tokens, stop\n']:
            with self.subTest(changed=changed[-80:]):
                p.write_text(changed)
                with self.assertRaises(ValueError):
                    reconcile(self.raw)

    def test_wrong_usage_totals_are_refused(self):
        p = next((self.raw / 'longmemeval-r1/results').glob('results_*.json'))
        result = json.loads(p.read_text())
        result['cost']['tokens_by_role']['reader']['prompt_tokens'] += 1
        p.write_text(json.dumps(result))
        with self.assertRaisesRegex(ValueError, 'token-usage mismatch'):
            reconcile(self.raw)

    def test_failed_cell_cannot_be_promoted_by_a_complete_log(self):
        p = self.raw / 'memoryagentbench-r3/status.json'
        p.write_text(json.dumps({'status': 'fail'}))
        with self.assertRaisesRegex(ValueError, 'incomplete cell'):
            reconcile(self.raw)


if __name__ == '__main__':
    unittest.main()
