"""Retained-data controls: no inference and no edits to historical source records."""
import hashlib
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from unittest.mock import patch
import report


class RecordTest(unittest.TestCase):
    def test_complete_retained_population_and_partition(self):
        result = report.report()
        for model, values in result['models'].items():
            self.assertEqual(set(values['replicates']), {'r1', 'r2', 'r3'})
            self.assertEqual(values['pooled']['overall']['n'], 1500)
            self.assertEqual(values['pooled']['abstention-overlapping']['n'], 90)
            for kind in ['overall'] + report.TYPES + ['abstention-overlapping']:
                pooled = values['pooled'][kind]
                self.assertEqual(sum(pooled['counts'].values()), pooled['n'])
                for cell in pooled['counts']:
                    self.assertEqual(pooled['counts'][cell], sum(
                        r[kind]['counts'][cell] for r in values['replicates'].values()))

    def test_changed_input_hash_fails_before_reporting(self):
        with tempfile.TemporaryDirectory() as temp:
            receipt = json.loads((report.HERE / 'inputs.json').read_text())
            first = next(iter(receipt))
            path = Path(temp) / first
            path.parent.mkdir(parents=True)
            path.write_bytes(b'changed')
            with patch.object(report, 'ROOT', Path(temp)), self.assertRaisesRegex(ValueError, 'pinned input changed'):
                report.report()

    def test_changed_official_label_fails_even_with_updated_receipt(self):
        self.assert_mutation_rejected(lambda data: data['rows'][0].update(label=not data['rows'][0]['label']),
                                      'official label changed')

    def test_missing_question_fails_even_with_updated_receipt(self):
        self.assert_mutation_rejected(lambda data: data['rows'].pop(), 'population is not complete')

    def assert_mutation_rejected(self, mutate, reason):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            receipt = json.loads((report.HERE / 'inputs.json').read_text())
            for name in receipt:
                dest = root / name
                dest.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(report.ROOT / name, dest)
            first = next(iter(receipt))
            path = root / first
            data = json.loads(path.read_text())
            mutate(data)
            path.write_text(json.dumps(data))
            receipt[first] = hashlib.sha256(path.read_bytes()).hexdigest()
            here = root / 'audit'
            here.mkdir()
            (here / 'inputs.json').write_text(json.dumps(receipt))
            with patch.object(report, 'ROOT', root), patch.object(report, 'HERE', here):
                with self.assertRaisesRegex(ValueError, reason): report.report()


if __name__ == '__main__': unittest.main()
