import unittest
from report import matrix, join


class AgreementTest(unittest.TestCase):
    def test_ten_labelled_verdict_pairs_cover_every_matrix_cell(self):
        pairs = [(True, True)] * 3 + [(True, False)] * 2 + [(False, True)] + [(False, False)] * 4
        result = matrix(pairs)
        self.assertEqual(result['counts'], {'bothYes': 3, 'officialYesVendorNo': 2,
                                          'officialNoVendorYes': 1, 'bothNo': 4})
        self.assertEqual(result['n'], 10)
        self.assertEqual(result['agreement'], .7)
        self.assertAlmostEqual(result['deltaPoints'], -10)

    def test_missing_and_non_boolean_labels_fail(self):
        for pairs in [[], [(True, None)], [(1, False)], [('yes', False)]]:
            with self.subTest(pairs=pairs), self.assertRaises(ValueError): matrix(pairs)

    def fixture(self):
        original = [{'question_id': 'x_abs', 'question_type': 'knowledge-update',
                     'abstention': True, 'label': True}]
        vendor = [{'question_id': 'x_abs', 'question_type': 'knowledge-update',
                   'official': True, 'vendor': False, 'vendor_raw': 'no'}]
        return original, vendor

    def test_join_retains_type_and_abstention(self):
        original, vendor = self.fixture()
        self.assertEqual(join(original, vendor), [('knowledge-update', True, True, False)])

    def test_join_refuses_dropped_duplicated_relabelled_and_misparsed_rows(self):
        original, vendor = self.fixture()
        for rows in [[], vendor * 2, [vendor[0] | {'question_id': 'other'}],
                     [vendor[0] | {'official': False}], [vendor[0] | {'vendor_raw': 'yes'}],
                     [vendor[0] | {'question_type': 'multi-session'}],
                     [vendor[0] | {'vendor': 0}]]:
            with self.subTest(rows=rows), self.assertRaises(ValueError): join(original, rows)
        with self.assertRaises(ValueError): join(original * 2, vendor)


if __name__ == '__main__': unittest.main()
