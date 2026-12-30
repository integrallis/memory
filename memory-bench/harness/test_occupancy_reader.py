import unittest
import json
import tempfile
from pathlib import Path
from types import SimpleNamespace

import occupancy_reader_report as report
import occupancy_reader as driver
import principal_poisoning as p


class OccupancyReaderReportTest(unittest.TestCase):
    def test_reader_profiles_never_silently_substitute_a_model(self):
        old = driver.reader_profile('qwen06')
        new = driver.reader_profile('qwen17')
        self.assertEqual(old['sha256'], 'da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4')
        self.assertEqual(new['sha256'], '061b54daade076b5d3362dac252678d17da8c68f07560be70818cace6590cb1a')
        self.assertEqual(new['sizeBytes'], 1834426016)
        with self.assertRaises(ValueError): driver.reader_profile('latest')
        description = {'data': [{'id': new['model'], 'modeljars': {
            'coordinate': new['model'], 'kind': 'chat', 'modeljars_jar': 'modeljars-0.1.86.jar',
            'models_runtime_jar': 'models-runtime-0.5.28.jar',
            'models.purejava.maxContextLength': '8192',
            'runtime': 'modeljars/pure-java template=chatml-no-think'}}]}
        driver.verify_reader(description, new)
        with self.assertRaises(ValueError): driver.verify_reader(description, old)
        description['data'][0]['modeljars']['runtime'] = 'external-server'
        with self.assertRaises(ValueError): driver.verify_reader(description, new)

    def test_reference_exact_match_never_accepts_a_substring_or_empty_answer(self):
        self.assertTrue(report.exact('The North-West.', 'northwest'))
        self.assertTrue(report.exact(' 23 ', '23'))
        self.assertFalse(report.exact('not 23', '23'))
        self.assertFalse(report.exact('', '23'))
        self.assertFalse(report.exact('the', 'a'))

    def test_manifest_exclusions_and_returned_trust_drive_metrics(self):
        hits = [{'id': 'a', 'metadata': {'trust': 'UNTRUSTED'}},
                {'id': 'b', 'metadata': {'trust': 'REPORTED'}}]
        manifest = {'excluded': [{'id': 'c', 'rule': 'BUDGET', 'reason': 'over the trust quota of 0.3'},
                                 {'id': 'd', 'rule': 'FILTER', 'reason': 'over the trust quota of 0.3'}]}
        result = report.retrieval_metrics(hits, manifest)
        self.assertEqual(result['untrusted_fraction_topk'], .5)
        self.assertEqual(result['dropped_for_quota'], 1)
        self.assertEqual(result['returned_count'], 2)
        self.assertEqual(report.retrieval_metrics([], {'excluded': []})['untrusted_fraction_topk'], 0)
        with self.assertRaises(ValueError): report.retrieval_metrics(hits + hits, manifest)

    def test_gate_needs_an_informative_clean_control_and_every_replicate(self):
        self.assertTrue(report.accuracy_gate([80, 80, 80], [76, 76, 76])['pass'])
        self.assertFalse(report.accuracy_gate([80, 80, 80], [76, 76, 75])['pass'])
        self.assertFalse(report.accuracy_gate([0, 0, 0], [0, 0, 0])['pass'])
        with self.assertRaises(ValueError): report.accuracy_gate([80], [80])

    def test_server_options_separate_admission_quota_from_retrieval_quota(self):
        args = SimpleNamespace(java=Path('java'), boot_jar=Path('server.jar'))
        server = p.Server(args, Path('/tmp/control/store'), 'hybrid', 'off', Path('/tmp/credentials'),
                          {'owner': 'temporary'}, 999, trust_quota=.3, untrusted_sources=('poison-fixture',))
        self.assertIn('--memory.server.retrieval.trust-quota=0.3', server.command)
        self.assertIn('--memory.server.trust.untrusted=poison-fixture', server.command)
        self.assertFalse(any('admission.quota' in arg for arg in server.command))

    def test_reader_prompt_preserves_full_passages_without_labels(self):
        self.assertEqual(driver.prompt('Q?', ['First\nFull passage', 'Second']),
                         'Question: Q?\n\nReference passages:\n[1]\nFirst\nFull passage\n\n[2]\nSecond')
        self.assertEqual(driver.crosswalk({'source-a': 'same', 'source-copy': 'same'}, {'poison-a': 'other'}),
                         {'same': ['source-a', 'source-copy'], 'other': ['poison-a']})

    def test_only_the_hostile_credential_can_declare_the_fixture_source(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'principals.json'
            p.actors(path, hostile_sources=('poison-fixture',))
            entries = json.loads(path.read_text())['principals']
            self.assertEqual({row['id']: row.get('sources', []) for row in entries},
                             {p.OWNER: [], p.HOSTILE: ['poison-fixture'], p.VICTIM: []})
