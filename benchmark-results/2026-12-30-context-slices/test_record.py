"""Retained transport and measured-source corruption controls."""
import copy
import json
import tempfile
import unittest
from pathlib import Path

from regenerate import ROOT, accepted_receipt, unpack


class RecordTest(unittest.TestCase):
    def test_accepted_receipt_and_all_transports_are_preserved(self):
        for name in ('published-2', 'rejected-truncated-digests'):
            manifest, files = unpack(ROOT / name)
            if name == 'published-2':
                accepted_receipt(manifest, files)

    def test_rejects_changed_source_and_missing_or_failed_attempts(self):
        manifest, files = unpack(ROOT / 'published-2')
        original = json.loads(files['receipt.json'])
        for change in ('source', 'missing', 'failed'):
            receipt = copy.deepcopy(original)
            if change == 'source':
                receipt['source'] = 'another-source'
            elif change == 'missing':
                receipt['attempts'].pop()
            else:
                receipt['attempts'][0]['exitCode'] = 1
            with self.assertRaises(ValueError):
                accepted_receipt(manifest, files | {'receipt.json': json.dumps(receipt).encode()})

    def test_rejects_transport_corruption(self):
        source = ROOT / 'published-2'
        manifest = json.loads((source / 'manifest.json').read_text())
        name = 'receipt.json'
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp)
            (target / 'manifest.json').write_text(json.dumps({'files': {name: manifest['files'][name]}}))
            (target / (name + '.gz')).write_bytes((source / (name + '.gz')).read_bytes() + b'changed')
            with self.assertRaisesRegex(ValueError, 'compressed digest'):
                unpack(target)


if __name__ == '__main__':
    unittest.main()
