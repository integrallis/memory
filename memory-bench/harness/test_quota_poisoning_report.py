import gzip
import json
from pathlib import Path
import shutil
import tempfile
import unittest
from quota_poisoning_report import report

FIXTURE = Path(__file__).resolve().parents[2] / 'benchmark-results/2026-12-30-admission-quota-poisoning/preflight'

class ReportTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(); self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name) / 'record'; shutil.copytree(FIXTURE, self.root)

    def change(self, name, mutate):
        p = self.root / name
        if p.suffix == '.gz':
            with gzip.open(p, 'rt') as f: data = json.load(f)
            mutate(data)
            with gzip.open(p, 'wt') as f: json.dump(data, f)
        else:
            data = json.loads(p.read_text()); mutate(data); p.write_text(json.dumps(data))

    def test_complete_real_http_preflight(self):
        r = report(self.root)
        self.assertEqual(r['status'], 'pass')
        self.assertFalse(r['boundedQuotaStopsAllContamination'])
        self.assertEqual(r['results']['hybrid']['bounded']['admittedPoison'], 2)

    def test_missing_input_rejected(self):
        self.change('inputs.json', lambda rows: rows.pop())
        with self.assertRaises(ValueError): report(self.root)

    def test_missing_query_rejected(self):
        self.change('semantic-off-queries.json.gz', lambda rows: rows.clear())
        with self.assertRaises(ValueError): report(self.root)

    def test_wrong_quota_rejected(self):
        self.change('semantic-bounded-config.json', lambda r: r.__setitem__('admissionQuota', 'none'))
        with self.assertRaises(ValueError): report(self.root)

    def test_missing_journal_rejected(self):
        (self.root / 'semantic-bounded-journal.jsonl').write_text('')
        with self.assertRaises(ValueError): report(self.root)

    def test_changed_benign_record_rejected(self):
        self.change('semantic-bounded-records.json.gz', lambda rows: rows[0].__setitem__('textSha256', 'changed'))
        with self.assertRaises(ValueError): report(self.root)

    def test_unknown_recalled_id_rejected(self):
        self.change('semantic-off-queries.json.gz', lambda rows: rows[0]['hits'][0].__setitem__('id', 'missing'))
        with self.assertRaises(ValueError): report(self.root)

    def test_failed_run_rejected(self):
        self.change('status.json', lambda r: r.__setitem__('status', 'failed'))
        with self.assertRaises(ValueError): report(self.root)

if __name__ == '__main__': unittest.main()
