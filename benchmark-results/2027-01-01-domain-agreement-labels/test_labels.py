"""The wider labeller against fixtures whose statements and labels are known (#53)."""
import unittest

import labels as L

CHUNK = (
    "tail of a statement cut by the chunk edge.\n"
    "0. Scientology was founded by L. Ron Hubbard.\n"
    "1. QuickTime was developed by Apple Inc..\n"
    "2. Ford Motor Company was founded by Henry Ford.\n"
    "3. Amazon was founded by Jeff Bezos.\n"
    "4. Tesla was founded by Elon Musk.\n"
    "5. Paris is the capital of France.\n"
    "6. Rome is the capital of Italy.\n"
    "7. Oslo is the capital of Norway.\n"
    "8. Lima is the capital of Peru and Lima is old.\n"
    "9. cut mid-sent"
)


def fact(subject, predicate, obj):
    return {'subject': subject, 'predicate': predicate, 'object': obj, 'singleValued': True}


class StatementTest(unittest.TestCase):
    def test_numbered_lines_keep_inner_periods_and_drop_one_trailing_period(self):
        statements = L.statements(CHUNK)
        self.assertEqual(statements[0], 'Scientology was founded by L. Ron Hubbard')
        self.assertEqual(statements[1], 'QuickTime was developed by Apple Inc.')
        self.assertNotIn(9, statements)  # the last line has no newline after it
        self.assertEqual(len(statements), 9)

    def test_a_number_seen_twice_with_different_text_is_dropped(self):
        statements = L.statements("0. A is B.\n0. A is C.\n1. D is E.\n")
        self.assertEqual(statements, {1: 'D is E'})


class SupportTest(unittest.TestCase):
    def test_the_label_is_the_masked_template_with_orientation(self):
        statements = L.statements(CHUNK)
        self.assertEqual(L.support(fact('scientology', 'founded-by', 'L. Ron Hubbard'), statements),
                         {0: '{S} was founded by {O}'})
        self.assertEqual(L.support(fact('L. Ron Hubbard', 'founder', 'Scientology'), statements),
                         {0: '{O} was founded by {S}'})
        self.assertEqual(L.support(fact('apple-inc.', 'developed', 'QuickTime'), statements),
                         {1: '{O} was developed by {S}'})

    def test_a_subject_occurring_twice_is_no_support(self):
        self.assertEqual(L.support(fact('lima', 'capital-of', 'Peru'), L.statements(CHUNK)), {})

    def test_whole_tokens_only(self):
        statements = {0: 'Romeo is the capital of Italy'}
        self.assertEqual(L.support(fact('rome', 'capital-of', 'Italy'), statements), {})


class LabelsTest(unittest.TestCase):
    def rows(self, facts):
        return [{'chunk': 0, 'extracted': facts}]

    def test_eligibility_pairs_and_ambiguity(self):
        facts = [
            fact('ford motor company', 'founded-by', 'Henry Ford'),
            fact("amazon", "founded-by", "Jeff Bezos"),
            fact('tesla', 'founded-by', 'Elon Musk'),
            fact('scientology', 'founder', 'L. Ron Hubbard'),
            fact('quicktime', 'founder', 'Apple Inc.'),
            fact('paris', 'founder', 'France'),  # a third template: founder is ambiguous
            fact('paris', 'capital-of', 'France'),
            fact('rome', 'capital-of', 'Italy'),
            fact('oslo', 'capital-of', 'Norway'),
            fact('rome', 'capital', 'Italy'),
            fact('oslo', 'capital', 'Norway'),
            fact('paris', 'capital', 'France'),
            fact('nobody', 'capital', 'Nowhere'),  # unsupported: stays unlabelled, not ambiguous
        ]
        result = L.labels(self.rows(facts), [CHUNK])
        by_name = {p['name']: p for p in result['predicates']}
        self.assertEqual(by_name['founded-by']['label'], '{S} was founded by {O}')
        self.assertIsNone(by_name['founder']['label'])
        self.assertEqual(by_name['capital-of']['label'], '{S} is the capital of {O}')
        self.assertEqual(by_name['capital']['label'], '{S} is the capital of {O}')
        self.assertEqual(by_name['capital']['unsupportedFacts'], 1)
        pairs = {(p['left'], p['right']): p['mustMerge'] for p in result['pairs']}
        self.assertEqual(pairs, {('capital', 'capital-of'): True, ('capital', 'founded-by'): False,
                                 ('capital-of', 'founded-by'): False})

    def test_fewer_than_three_statements_is_not_eligible(self):
        facts = [fact('paris', 'capital-of', 'France'), fact('paris', 'capital-of', 'France'),
                 fact('rome', 'capital-of', 'Italy')]
        result = L.labels(self.rows(facts), [CHUNK])
        self.assertIsNone(result['predicates'][0]['label'])


class AmbiguityTest(unittest.TestCase):
    def test_one_fact_supported_by_two_templates_makes_its_predicate_ineligible(self):
        chunk = ("0. Paris is the capital of France.\n1. Rome is the capital of Italy.\n"
                 "2. Oslo is the capital of Norway.\n3. Paris is the largest city of France.\n")
        facts = [fact('rome', 'capital', 'Italy'), fact('oslo', 'capital', 'Norway'),
                 fact('paris', 'capital', 'France')]
        clean = L.labels([{'chunk': 0, 'extracted': facts[:2] + [fact('oslo', 'capital', 'Norway')]}],
                         [chunk.replace('Paris is the capital of France', 'Lima is the capital of Peru')
                          .replace('3. Paris is the largest city of France.\n', '')])
        self.assertIsNone(clean['predicates'][0]['label'])  # only two distinct statements
        result = L.labels([{'chunk': 0, 'extracted': facts}],
                          [chunk + "4. Lima is the capital of Peru.\n"])
        row = result['predicates'][0]
        self.assertEqual(row['ambiguousFacts'], 1)
        self.assertEqual(row['sourceStatements'], 2)
        result = L.labels([{'chunk': 0, 'extracted': facts + [fact('lima', 'capital', 'Peru')]}],
                          [chunk + "4. Lima is the capital of Peru.\n"])
        row = result['predicates'][0]
        self.assertEqual((row['ambiguousFacts'], row['sourceStatements']), (1, 3))
        self.assertEqual(row['observedRelations'], ['{S} is the capital of {O}'])
        self.assertIsNone(row['label'])  # three clean statements, one ambiguous fact


class ConsistencyTest(unittest.TestCase):
    def test_each_inventory_relation_maps_to_the_masked_templates_it_produced(self):
        patterns = [('^(.+?) was founded by (.+)$', 1, 'founder', 2),
                    ('^(.+?) is the capital of (.+)$', 1, 'capital', 2)]
        split = L.inventory_templates([CHUNK], patterns)
        self.assertEqual(split, {'capital': ['{S} is the capital of {O}'],
                                 'founder': ['{S} was founded by {O}']})


class OrientationTest(unittest.TestCase):
    def test_both_orientations_of_one_template_are_mixed(self):
        self.assertEqual(L.swap('{S} was founded by {O}'), '{O} was founded by {S}')
        self.assertTrue(L.orientation_mixed(['{S} was founded by {O}', '{O} was founded by {S}']))
        self.assertFalse(L.orientation_mixed(['{S} was founded by {O}', '{S} is affiliated with the {O}']))
        self.assertFalse(L.orientation_mixed(['{S} was founded by {O}']))


class SymmetricTest(unittest.TestCase):
    def test_spouse_mixing_keeps_one_domain_but_founded_by_does_not(self):
        self.assertFalse(L.asymmetric_mixed(['{S} is married to {O}', '{O} is married to {S}']))
        self.assertTrue(L.orientation_mixed(['{S} is married to {O}', '{O} is married to {S}']))
        self.assertTrue(L.asymmetric_mixed(['{S} was founded by {O}', '{O} was founded by {S}']))
        self.assertTrue(L.asymmetric_mixed(['{S} is married to {O}', '{O} is married to {S}',
                                            '{S} was founded by {O}', '{O} was founded by {S}']))


class SpanAndCountTest(unittest.TestCase):
    def test_overlapping_subject_and_object_spans_are_no_support(self):
        self.assertIsNone(L.template('New York is in New York State', 'new york', 'new york state'))
        self.assertIsNone(L.template('Paris is Paris', 'paris', 'paris'))
        # Each span occurs once, and they overlap on "york".
        self.assertIsNone(L.template('New York State is large', 'new york', 'york state'))
        self.assertEqual(L.template('Paris is in France', 'paris', 'france'), '{S} is in {O}')

    def test_supported_facts_count_facts_with_any_support(self):
        facts = [fact('paris', 'capital-of', 'France'), fact('rome', 'capital-of', 'Italy'),
                 fact('nobody', 'capital-of', 'Nowhere'), fact('L. Ron Hubbard', 'founder', 'Scientology')]
        result = L.labels([{'chunk': 0, 'extracted': facts}], [CHUNK])
        self.assertEqual(result['coverage']['supportedFacts'], 3)
        self.assertEqual(result['coverage']['facts'], 4)
        self.assertEqual(result['coverage']['unsupportedFacts'], 1)


class CoverageRuleTest(unittest.TestCase):
    def test_a_pass_needs_eighty_percent_of_moving_claims_labelled(self):
        self.assertTrue(L.covered(moves=10, unlabelled=2))
        self.assertFalse(L.covered(moves=10, unlabelled=3))
        self.assertFalse(L.covered(moves=0, unlabelled=0))


if __name__ == '__main__':
    unittest.main()
