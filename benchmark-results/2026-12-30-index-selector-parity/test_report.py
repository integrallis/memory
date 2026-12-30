import copy
import unittest
import report


class ReportTest(unittest.TestCase):
    def fixture(self):
        native = {'docs': {'a': 'old', 'b': 'new', 'c': 'noise'}, 'gold': {'b', 'c'}, 'dates': {'a': 1, 'b': 2, 'c': 0}, 'nativeGold': {'answer_1#0', 'answer_2#0'}}
        arms = []
        for selector, cap in sorted(report.ARMS):
            selected = ['a'] if selector == 'BY_ID' else ['b']
            arms.append({'selector': selector, 'cap': cap, 'k': 1, 'budgetTokens': 4000 if cap == 60 else 12800,
                         'tokens': 100, 'indexBytes': 500, 'indexLines': 10, 'overflowPages': 1,
                         'selected': selected, 'recalled': ['b'], 'unlimitedPrefix': ['a'],
                         'selectionScore': report.score(selected, native['gold']), 'recallScore': report.score(['b'], native['gold']),
                         'prefixScore': report.score(['a'], native['gold'])})
        return {'records': 3, 'gold': ['b', 'c'], 'nativeGold': ['answer_1#0', 'answer_2#0'], 'unlimitedIds': ['a', 'b', 'c'], 'arms': arms}, native

    def test_valid_control_and_metric_distinction(self):
        row, native = self.fixture()
        report.validate_row(row, native)
        self.assertEqual({'recall': .5, 'any': True, 'all': False}, report.score(['b'], native['gold']))
        self.assertEqual('MOST_RECENT', report.summarize([row])['qualifiedSelector'])

    def test_corrupt_rows_are_refused(self):
        row, native = self.fixture()
        for key, value in [('tokens', 20000), ('k', 61), ('selected', ['c']), ('recalled', ['outside']),
                           ('unlimitedPrefix', ['b']), ('overflowPages', 0), ('selectionScore', {'recall': 1, 'any': True, 'all': True})]:
            with self.subTest(key=key):
                wrong = copy.deepcopy(row)
                wrong['arms'][0][key] = value
                with self.assertRaises(ValueError):
                    report.validate_row(wrong, native)

    def test_missing_and_duplicate_arms_or_gold_are_refused(self):
        row, native = self.fixture()
        for mutation in ('arm', 'gold', 'duplicate'):
            wrong = copy.deepcopy(row)
            if mutation == 'arm': wrong['arms'].pop()
            elif mutation == 'gold': wrong['gold'] = ['a']
            else: wrong['arms'][1] = wrong['arms'][0]
            with self.assertRaises(ValueError): report.validate_row(wrong, native)


if __name__ == '__main__':
    unittest.main()
