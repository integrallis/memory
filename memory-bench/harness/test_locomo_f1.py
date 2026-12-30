"""Native F1 scoring must never construct or call an LLM judge."""
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

with patch.dict(os.environ):
    import check_cost_block as fixtures
import run_locomo


class NativeF1Test(unittest.TestCase):
    def test_real_runner_records_reader_probe_and_no_judge(self):
        server = fixtures.FakeServer()
        fixtures.FakeOpenAI.calls = []
        with tempfile.TemporaryDirectory() as directory, \
             patch.dict(os.environ, {'MEMORY_TOKEN': fixtures.CHECK_TOKEN}), \
             patch.object(sys, 'argv', ['runner', '--model', 'openai:' + fixtures.READER,
                          '--judge-mode', 'f1', '--dataset', 'unused', '--output-dir', directory]), \
             patch.object(run_locomo, 'load_dataset', return_value=([fixtures.locomo_conversation(1)], '0' * 64)), \
             patch.object(run_locomo, 'Judge', side_effect=AssertionError('judge must not be constructed')), \
             patch.object(fixtures.requests, 'get', server.get), \
             patch.object(fixtures.requests, 'post', server.post), \
             patch.object(fixtures.requests, 'delete', server.delete), \
             patch.object(fixtures.openai, 'OpenAI', fixtures.FakeOpenAI), \
             patch.object(fixtures.model_ids, 'hosted_key', return_value='unused-by-fake'):
            run_locomo.main()
            result = json.loads(next(Path(directory).glob('results_*.json')).read_text())
        self.assertIsNone(result['judge_model'])
        self.assertIsNone(result['protocol']['judge'])
        self.assertEqual({'enabled': False, 'reason': 'native LoCoMo F1 only'}, result['judge_protocol'])
        self.assertIsNone(result['judged']['overall'])
        self.assertEqual(0, result['judged']['n'])
        self.assertEqual(2, result['judged']['locomo_f1']['n'])
        self.assertEqual(0, result['question_failures'])
        self.assertEqual({'reader': 3}, result['cost']['hosted_calls_by_role'])
        self.assertEqual({'reader': 1}, result['cost']['preflight_calls_by_role'])
        self.assertEqual(3, len(fixtures.FakeOpenAI.calls))
        self.assertEqual({}, result['judge_models_resolved'])

    def test_f1_refuses_an_explicit_unused_judge_before_calls(self):
        with patch.object(sys, 'argv', ['runner', '--judge-mode', 'f1',
                          '--judge-model', 'openai:' + fixtures.READER]), \
             patch.object(run_locomo, 'probe', side_effect=AssertionError('no calls')):
            with self.assertRaisesRegex(SystemExit, 'judge-model'):
                run_locomo.main()


if __name__ == '__main__':
    unittest.main()
