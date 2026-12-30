import copy
import json
from pathlib import Path
import tempfile
import unittest

from verify_record import verify, verify_header

HERE = Path(__file__).resolve().parent


class RecordIntegrityTest(unittest.TestCase):
    def test_published_record_is_complete_and_consistent(self):
        verify(HERE)

    def test_changed_provenance_and_settings_are_refused(self):
        header = json.loads((HERE / 'raw/observations.jsonl').read_text().splitlines()[0])
        mutations = [('sourceCommit', '0' * 40), ('dimension', 384), ('workers', 2),
                     ('prefixes', 'query:'), ('touch', True), ('weightsSha256', '0' * 64),
                     ('inputSha256', '0' * 64), ('boundedInputSha256', '0' * 64),
                     ('maxHeapBytes', 4 * 1024**3)]
        for key, value in mutations:
            with self.subTest(key=key):
                changed = copy.deepcopy(header)
                changed[key] = value
                with self.assertRaises(ValueError):
                    verify_header(changed, HERE)
        for key, value in [('similarityFloor', 0), ('semanticWeight', .8),
                           ('lexicalEnabled', True), ('recencyEnabled', True)]:
            with self.subTest(setting=key):
                changed = copy.deepcopy(header)
                changed['settings'][key] = value
                with self.assertRaises(ValueError):
                    verify_header(changed, HERE)

    def test_changed_raw_stream_is_refused_before_scoring(self):
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            (root / 'raw').mkdir()
            original = (HERE / 'raw/observations.jsonl').read_bytes()
            (root / 'raw/observations.jsonl').write_bytes(original + b'\n')
            with self.assertRaisesRegex(ValueError, 'raw stream'):
                verify(root)


if __name__ == '__main__':
    unittest.main()
