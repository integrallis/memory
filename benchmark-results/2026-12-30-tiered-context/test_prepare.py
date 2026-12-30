"""Parser boundary controls; no generated corpus is used as evidence."""
import tempfile
import unittest
from pathlib import Path
import prepare


class NativeInputControls(unittest.TestCase):
    def test_modified_native_data_is_refused_before_parsing(self):
        with tempfile.TemporaryDirectory() as d:
            (Path(d) / 'longmemeval-s.json').write_text('[]')
            with self.assertRaisesRegex(ValueError, 'native digest mismatch'):
                prepare.load(Path(d))

    def test_occurrence_ids_do_not_collapse_repeated_session_names(self):
        self.assertNotEqual(prepare.identity('lme-session', 1, 2), prepare.identity('lme-session', 1, 3))
        self.assertNotEqual(prepare.identity('lme-session', 1, 2), prepare.identity('lme-session', 2, 2))

    def test_missing_derivative_stays_unavailable(self):
        for value in (None, [], {}, '  '):
            self.assertEqual(prepare.record('x', 'source', 'date', value, 'model', 'v1')['summary'], '')
        self.assertEqual(prepare.record('x', 'source', 'date', 'brief', 'model', 'v1')['summary'], 'brief')


if __name__ == '__main__': unittest.main()
