import unittest

from summarize import bootstrap, decision, file_precision, validate


class OutcomeSummaryTest(unittest.TestCase):
    def test_file_union_precision_and_empty_failure(self):
        self.assertEqual(.5, file_precision([['hit.py', 'miss.py'], ['hit.py']], ['hit.py']))
        self.assertEqual(0, file_precision([[]], ['hit.py']))

    def test_paired_bootstrap_retains_pairing_and_reproduces(self):
        groups = {'a': [.2] * 7, 'b': [.2] * 8}
        self.assertEqual(bootstrap(groups), bootstrap(groups))
        low, high = bootstrap(groups)
        self.assertAlmostEqual(.2, low)
        self.assertAlmostEqual(.2, high)
        self.assertEqual((0, 0), bootstrap({'a': [0] * 5, 'b': [0] * 5}))

    def test_gate_needs_both_datasets_and_failed_slot_threshold(self):
        passes = dict(queries=12, repositories=2, ci95=[.01, .2], unresolved_occupancy=.3)
        self.assertEqual('PASS', decision({'python': passes, 'java': passes}))
        for override in ({'ci95': [-.01, .2]}, {'ci95': [-.2, -.1]}, {'unresolved_occupancy': .19}):
            self.assertEqual('KILL', decision({'python': passes, 'java': {**passes, **override}}))
        self.assertEqual('NO DATA', decision({'python': passes, 'java': {**passes, 'queries': 9}}))

    def test_partial_records_are_not_a_null_result(self):
        for rows in ([], [{'kind': 'start'}], [{'kind': 'complete', 'observations': 0}]):
            with self.assertRaises(ValueError):
                validate(rows)


if __name__ == '__main__':
    unittest.main()
