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

    def change(self, name, mutate):
        path = self.root / 'raw' / name
        value = json.loads(path.read_text())
        mutate(value)
        path.write_text(json.dumps(value))
        p = self.root / 'raw/publication.json'
        manifest = json.loads(p.read_text())
        manifest[name]['published_sha256'] = hashlib.sha256(path.read_bytes()).hexdigest()
        p.write_text(json.dumps(manifest))

    def test_complete_record(self):
        result = summarize(self.root)
        self.assertEqual(result['gate'], 'pass')
        self.assertEqual(len(result['rows']), 12)

    def test_modified_observation_is_refused(self):
        with (self.root / 'raw/2-indexed.json').open('a') as stream:
            stream.write(' ')
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_missing_fork_is_refused_even_with_updated_digest(self):
        self.change('2-indexed.json', lambda cells: cells[0]['primaryMetric']['rawData'].pop())
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_failed_final_idle_sample_is_refused(self):
        files = list((self.root / 'raw').glob('preflight-before-timing-sample-*.json'))
        name = max(files, key=lambda p: int(p.stem.rsplit('-', 1)[1])).name
        self.change(name, lambda sample: sample['idle_percent'].__setitem__(-1, 89.9))
        with self.assertRaises(AssertionError): summarize(self.root)

    def test_misreported_mean_is_refused(self):
        self.change('2-indexed.json', lambda cells: cells[0]['primaryMetric'].__setitem__('score', 1))
        with self.assertRaises(AssertionError): summarize(self.root)

if __name__ == '__main__': unittest.main()
