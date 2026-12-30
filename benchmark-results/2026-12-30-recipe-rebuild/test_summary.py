import hashlib
import json
import shutil
import tempfile
import unittest
from pathlib import Path
from summarize import HERE, summarize

class RecordTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / 'record'
        shutil.copytree(HERE, self.root)

    def mutate(self, field, value):
        name = 'raw/measured/replicate-2/result.json'
        p = self.root / name
        r = json.loads(p.read_text()); r[field] = value
        p.write_text(json.dumps(r))
        p = self.root / 'publication.json'
        manifest = json.loads(p.read_text())
        manifest[name]['published_sha256'] = hashlib.sha256((self.root / name).read_bytes()).hexdigest()
        p.write_text(json.dumps(manifest))

    def test_complete_record(self):
        self.assertEqual(len(summarize(self.root)['replicates']), 3)

    def test_changed_bytes_rejected(self):
        with (self.root / 'raw/measured/replicate-1/result.json').open('a') as f: f.write(' ')
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_partial_rebuild_rejected(self):
        self.mutate('reindexed', 9)
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_reopen_embedding_rejected(self):
        self.mutate('reopenEmbeddingCalls', 1)
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_failed_parity_rejected(self):
        self.mutate('freshBParity', False)
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_misreported_cost_rejected(self):
        self.mutate('totalRebuildNanos', 0)
        with self.assertRaises(AssertionError): summarize(self.root)

if __name__ == '__main__': unittest.main()
