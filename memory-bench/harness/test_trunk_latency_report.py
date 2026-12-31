import copy
import unittest

import trunk_latency_report as report


class TrunkLatencyReportTest(unittest.TestCase):
    def sample(self):
        trace = [{'id': str(i), 'ordinal': i, 'phase': 'warmup' if i < 2 else 'measured',
                  'method': 'PUT' if i % 2 == 0 else 'DELETE'} for i in range(8)]
        writes = [dict(row, storedId='stored-' + row['id'], startNs=i * 100, endNs=i * 100 + 20,
                       status=200, responseSha256='a' * 64,
                       returnedId='new-' + row['id'] if row['method'] == 'PUT' else None)
                  for i, row in enumerate(trace)]
        rebuilds = [{'startNs': 0, 'endNs': 800, 'status': 200, 'responseSha256': 'b' * 64,
                     'ids': ['trunk']}]
        return trace, writes, rebuilds

    def test_overlap_and_nearest_rank_use_raw_intervals(self):
        trace, writes, rebuilds = self.sample()
        result = report.summarize(trace, writes, rebuilds, contended=True, minimum_overlap=3)
        self.assertEqual(result['PUT']['all']['count'], 3)
        self.assertEqual(result['DELETE']['overlap']['count'], 3)
        self.assertEqual(result['PUT']['all']['p99Ns'], 20)
        self.assertEqual(report.distribution(list(range(1, 101)))['p99Ns'], 99)
        self.assertFalse(report.overlaps({'startNs': 1, 'endNs': 2}, {'startNs': 2, 'endNs': 3}))

    def test_missing_reordered_duplicate_failed_and_invalid_intervals_are_rejected(self):
        trace, writes, rebuilds = self.sample()
        invalid = [writes[:-1], writes[::-1], [writes[0]] + writes[1:-1] + [writes[0]]]
        for key, value in [('status', 500), ('startNs', -1), ('endNs', 0),
                           ('responseSha256', ''), ('returnedId', None), ('storedId', '')]:
            changed = copy.deepcopy(writes); changed[0][key] = value; invalid.append(changed)
        for rows in invalid:
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                report.summarize(trace, rows, rebuilds, contended=True, minimum_overlap=3)

    def test_insufficient_overlap_is_not_a_null_effect(self):
        trace, writes, rebuilds = self.sample()
        for rows in [[], [dict(rebuilds[0], startNs=1000, endNs=2000)]]:
            with self.assertRaisesRegex(ValueError, 'insufficient'):
                report.summarize(trace, writes, rows, contended=True, minimum_overlap=3)
        with self.assertRaises(ValueError):
            report.summarize(trace, writes, rebuilds, contended=False)

    def test_material_signal_requires_all_three_pairs(self):
        def fork(value):
            return {method: {'all': {'p99Ns': value}} for method in ['PUT', 'DELETE']}
        self.assertTrue(report.material_signal([fork(10)] * 3, [fork(12)] * 3)['PUT']['material'])
        self.assertFalse(report.material_signal([fork(10)] * 3, [fork(12), fork(12), fork(10)])['PUT']['material'])
        with self.assertRaises(ValueError): report.material_signal([fork(10)], [fork(12)])
