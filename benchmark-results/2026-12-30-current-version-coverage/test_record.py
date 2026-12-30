"""Retained transport and measured-source corruption controls."""
import copy
import hashlib
import io
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

from fetch_data import fetch

from regenerate import ROOT, accepted_receipt, unpack


class RecordTest(unittest.TestCase):
    def test_accepted_receipt_and_all_transports_are_preserved(self):
        for name in ('published-1',):
            manifest, files = unpack(ROOT / name)
            if name == 'published-1':
                accepted_receipt(manifest, files)

    def test_rejects_changed_source_and_missing_or_failed_attempts(self):
        manifest, files = unpack(ROOT / 'published-1')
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
        source = ROOT / 'published-1'
        manifest = json.loads((source / 'manifest.json').read_text())
        name = 'receipt.json'
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp)
            (target / 'manifest.json').write_text(json.dumps({'files': {name: manifest['files'][name]}}))
            (target / (name + '.gz')).write_bytes((source / (name + '.gz')).read_bytes() + b'changed')
            with self.assertRaisesRegex(ValueError, 'compressed digest'):
                unpack(target)


class FetchTest(unittest.TestCase):
    def test_changed_cache_is_preserved_without_network(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'input.json'
            target.write_bytes(b'changed')
            with patch('urllib.request.urlopen') as network:
                with self.assertRaisesRegex(ValueError, 'cached dataset digest changed'):
                    fetch('https://example.invalid/data', hashlib.sha256(b'expected').hexdigest(), target)
                network.assert_not_called()
            self.assertEqual(target.read_bytes(), b'changed')

    def test_bad_download_is_not_published_and_temporary_file_is_removed(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'input.json'
            with patch('urllib.request.urlopen', return_value=io.BytesIO(b'wrong')):
                with self.assertRaisesRegex(ValueError, 'download digest changed'):
                    fetch('https://example.invalid/data', hashlib.sha256(b'expected').hexdigest(), target)
            self.assertEqual(list(Path(tmp).iterdir()), [])

    def test_verified_download_is_published_and_reused(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = Path(tmp) / 'input.json'
            expected = hashlib.sha256(b'expected').hexdigest()
            with patch('urllib.request.urlopen', return_value=io.BytesIO(b'expected')) as network:
                fetch('https://example.invalid/data', expected, target)
                fetch('https://example.invalid/data', expected, target)
                network.assert_called_once()
            self.assertEqual(target.read_bytes(), b'expected')


if __name__ == '__main__':
    unittest.main()
