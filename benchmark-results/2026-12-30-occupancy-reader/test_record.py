import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
import regenerate


class IncompleteRecordTest(unittest.TestCase):
    def test_incomplete_record_cannot_be_a_quality_qualification(self):
        out = regenerate.summarize()
        self.assertEqual(out['observedCompletions'],146)
        self.assertFalse(out['accuracyQualified'])
        self.assertEqual(out['expectedCompletions'],1200)

    def test_changed_failed_status_is_refused(self):
        with tempfile.TemporaryDirectory() as temp:
            path=Path(temp); (path/'status.json').write_text(json.dumps({'status':'complete'}))
            with patch.object(regenerate,'ATTEMPT',path):
                with self.assertRaisesRegex(ValueError,'failed attempt status changed'): regenerate.summarize()


if __name__ == '__main__': unittest.main()
