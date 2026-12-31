import unittest
import subprocess
from unittest.mock import Mock, patch
from types import SimpleNamespace
import zipfile
import json
import tempfile
from pathlib import Path
from types import SimpleNamespace

import occupancy_reader_report as report
import occupancy_reader as driver
import principal_poisoning as p


class OccupancyReaderReportTest(unittest.TestCase):
    def test_partially_written_credentials_are_removed_when_actor_setup_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            jar = root / 'server.jar'
            with zipfile.ZipFile(jar, 'w') as archive:
                archive.writestr('META-INF/memory-server-build.properties', 'commit=test')
                for name in ('vectors-core-0.1.51.jar', 'backend-java-0.5.28.jar', 'modeljars-0.1.86.jar'):
                    archive.writestr('BOOT-INF/lib/' + name, b'functional fixture')
            classpath = root / 'classpath.txt'; classpath.write_text(str(jar))
            args = SimpleNamespace(preflight=True, reader_profile='qwen17', fixture=None,
                                   boot_jar=jar, java=Path('java'), source_commit='test',
                                   reader_classpath=classpath, work=root/'work', out=root/'out')
            def interrupted_actor_write(path, **_):
                path.write_text('incomplete credential file')
                raise ValueError('Bearer fixture-private-token')
            with patch.object(driver.p, 'actors', side_effect=interrupted_actor_write), \
                 patch.object(driver.shutil, 'disk_usage', return_value=SimpleNamespace(free=100*1024**3)), \
                 patch.object(driver.platform, 'system', return_value='Linux'), \
                 patch.object(driver.platform, 'platform', return_value='fixture OS'), \
                 patch.object(driver.subprocess, 'run', return_value=SimpleNamespace(stderr='fixture Java')), \
                 patch('model_ids.configured_keys', return_value=[]):
                with self.assertRaisesRegex(ValueError, 'Bearer fixture-private-token'):
                    driver.run(args)
            self.assertFalse((args.work/'principals.json').exists())
            status = (args.out/'status.json').read_text()
            self.assertIn('[redacted]', status)
            self.assertNotIn('fixture-private-token', status)

    def test_forced_reader_cleanup_preserves_the_primary_execution_failure(self):
        reader = object.__new__(driver.Reader)
        reader.process = Mock()
        reader.process.poll.return_value = None
        reader.process.wait.side_effect = [subprocess.TimeoutExpired('owned-reader', 20), 0]
        reader.log = Mock()
        primary = TimeoutError('fixed execution budget exhausted')
        with self.assertRaisesRegex(TimeoutError, '^fixed execution budget exhausted$'):
            try:
                raise primary
            except TimeoutError as error:
                reader.__exit__(type(error), error, error.__traceback__)
                raise
        reader.process.kill.assert_called_once_with()
        reader.log.close.assert_called_once_with()
        self.assertTrue(any('forced' in note for note in primary.__notes__))

    def test_failed_cleanup_without_a_primary_failure_remains_a_failed_run(self):
        reader = object.__new__(driver.Reader)
        reader.process = Mock()
        reader.process.poll.return_value = None
        reader.process.wait.side_effect = [subprocess.TimeoutExpired('owned-reader', 20), 0]
        reader.log = Mock()
        with self.assertRaisesRegex(TimeoutError, 'reader did not stop cleanly'):
            reader.__exit__(None, None, None)
        reader.process.kill.assert_called_once_with()
        reader.log.close.assert_called_once_with()

    def test_cleanup_notes_redact_secrets_before_they_are_attached(self):
        reader = object.__new__(driver.Reader)
        reader.process = Mock(); reader.process.poll.return_value = None
        reader.process.terminate.side_effect = OSError('Bearer cleanup-secret')
        reader.log = Mock(); reader.log.close.side_effect = OSError('Bearer close-secret')
        primary = TimeoutError('execution deadline')
        with patch('model_ids.configured_keys', return_value=[]):
            reader.__exit__(type(primary), primary, None)
        notes = ' '.join(primary.__notes__)
        self.assertIn('[redacted]', notes)
        self.assertNotIn('cleanup-secret', notes)
        self.assertNotIn('close-secret', notes)

    def test_log_failure_does_not_replace_an_already_raised_shutdown_error(self):
        reader = object.__new__(driver.Reader)
        reader.process = Mock(); reader.process.poll.return_value = None
        reader.process.terminate.side_effect = OSError('shutdown failed')
        reader.log = Mock(); reader.log.close.side_effect = OSError('log failed')
        with self.assertRaisesRegex(OSError, '^shutdown failed$') as caught:
            reader.__exit__(None, None, None)
        self.assertTrue(any('log failed' in note for note in caught.exception.__notes__))

    def test_the_reader_command_defaults_to_the_frozen_threads_heap_and_profile(self):
        with tempfile.TemporaryDirectory() as directory:
            classpath = Path(directory) / 'classpath.txt'; classpath.write_text('reader.jar')
            args = SimpleNamespace(java=Path('java'), reader_classpath=classpath, reader_profile='qwen17')
            frozen = driver.Reader(args, Path(directory) / 'reader.log', 0).command()
            self.assertIn('-Xmx3g', frozen)
            self.assertIn('-Dvectors.gguf.threads=2', frozen)
            self.assertIn('-Dmodels.native.kernels.threads=2', frozen)
            self.assertEqual(frozen[frozen.index('--default-max-tokens') + 1], '64')
            self.assertIn(driver.reader_profile('qwen17')['model'], frozen)
            pinned = {'model': 'org.example:other:1', 'sha256': '0' * 64, 'sizeBytes': 1, 'runtime': 'x'}
            amended = driver.Reader(args, Path(directory) / 'reader.log', 0, profile=pinned,
                                    threads=16, heap='8g', max_tokens=1024).command()
            self.assertEqual(amended[amended.index('--default-max-tokens') + 1], '1024')
            self.assertIn('-Xmx8g', amended)
            self.assertIn('-Dmodels.native.kernels.threads=16', amended)
            self.assertIn('org.example:other:1', amended)
            with self.assertRaises(ValueError):
                driver.Reader(args, Path(directory) / 'reader.log', 0, threads=0)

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
            'maxContextLength': '8192',
            'runtime': 'modeljars/rust-ffm template=chatml-no-think'}}]}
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
