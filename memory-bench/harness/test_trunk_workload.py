import copy
import unittest
import trunk_workload as t


def rewrite(subject, predicate, old, new):
    return {'subject': subject, 'relation_id': predicate, 'prompt': '{} lives in',
            'question': 'Where does ' + subject + ' live?',
            'target_true': {'str': old}, 'target_new': {'str': new}}


class TrunkWorkloadTest(unittest.TestCase):
    def test_first_native_key_and_update_target_are_preserved(self):
        first = rewrite('A', 'P1', 'North', 'South')
        second = rewrite('B', 'P1', 'East', 'West')
        source = [{'case_id': 7, 'requested_rewrite': [first, second]},
                  {'case_id': 8, 'requested_rewrite': [dict(first, target_new={'str': 'Later'})]}]
        rows = t.derive(source)
        self.assertEqual(len(rows), 2)
        self.assertEqual(rows[0]['text'], 'A lives in North')
        self.assertEqual(rows[0]['updatedText'], 'Where does A live? North')
        self.assertEqual(rows[0]['nativeId'], 'case7/rewrite0')
        self.assertEqual(rows[1]['subject'], 'B')
        self.assertNotEqual(rows[0]['id'], rows[1]['id'])
        self.assertEqual(rows, t.derive(copy.deepcopy(source)))

    def test_conflicting_originals_and_missing_source_fields_are_not_silently_dropped(self):
        a = rewrite('A', 'P1', 'North', 'South')
        b = dict(a, target_true={'str': 'Conflicting'})
        with self.assertRaises(ValueError): t.derive([{'case_id': 1, 'requested_rewrite': [a, b]}])
        for key in ['subject', 'relation_id', 'prompt', 'question', 'target_true', 'target_new']:
            invalid = copy.deepcopy(a); del invalid[key]
            with self.subTest(key=key), self.assertRaises(ValueError):
                t.derive([{'case_id': 1, 'requested_rewrite': [invalid]}])

    def test_fixed_trace_does_not_reuse_or_drop_a_claim(self):
        rows = t.derive([{'case_id': 1, 'requested_rewrite':
                         [rewrite(str(i), 'P1', 'North', 'South') for i in range(8)]}])
        trace = t.trace(rows, warmup=2, measured=6)
        self.assertEqual([r['method'] for r in trace], ['PUT', 'DELETE'] * 4)
        self.assertEqual([r['phase'] for r in trace], ['warmup'] * 2 + ['measured'] * 6)
        self.assertEqual(len({r['id'] for r in trace}), 8)
        self.assertEqual([r['ordinal'] for r in trace], list(range(8)))
        with self.assertRaises(ValueError): t.trace(rows, warmup=2, measured=8)
