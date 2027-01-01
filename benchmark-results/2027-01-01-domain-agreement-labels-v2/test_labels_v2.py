"""The template labeller against fixtures with known relations (#53)."""
import unittest

import labels_v2 as L

INVENTORY = {'P112': ['{} was founded by'], 'P36': ['The capital of {} is'],
             'P27': ['{} is a citizen of'], 'P740': ['{} was founded in the city of']}

CHUNK = (
    "0. Scientology was founded by L. Ron Hubbard.\n"
    "1. Ford Motor Company was founded by Henry Ford.\n"
    "2. Amazon was founded by Jeff Bezos.\n"
    "3. The capital of France is Paris.\n"
    "4. The capital of Italy is Rome.\n"
    "5. The capital of Norway is Oslo.\n"
    "6. Cessna was founded in the city of Wichita.\n"
    "7. Nobody knows this sentence.\n"
)


def fact(subject, predicate, obj):
    return {'subject': subject, 'predicate': predicate, 'object': obj, 'singleValued': True}


class StatementRelationTest(unittest.TestCase):
    def test_a_statement_is_a_completed_prompt(self):
        matchers = L.matchers(INVENTORY)
        self.assertEqual(L.relation('Scientology was founded by L. Ron Hubbard', matchers),
                         ('P112', 'scientology', 'l ron hubbard'))
        self.assertEqual(L.relation('The capital of France is Paris', matchers), ('P36', 'france', 'paris'))
        self.assertIsNone(L.relation('Nobody knows this sentence', matchers))

    def test_a_statement_matching_two_prompts_is_ambiguous(self):
        matchers = L.matchers({'A': ['{} was founded by'], 'B': ['{} was founded']})
        self.assertEqual(L.relation('X was founded by Y', matchers), L.AMBIGUOUS)

    def test_amendment_a1_lets_the_most_specific_prompt_win(self):
        matchers = L.matchers({'P1308': ['The {} is'], 'P50': ['The author of {} is']})
        self.assertEqual(L.relation('The author of 1984 is George Orwell', matchers), L.AMBIGUOUS)
        self.assertEqual(L.relation('The author of 1984 is George Orwell', matchers, most_specific=True),
                         ('P50', '1984', 'george orwell'))
        tie = L.matchers({'A': ['{} is in'], 'B': ['{} is at']})
        self.assertEqual(L.relation('X is in Y is at Z', tie, most_specific=True), L.AMBIGUOUS)
        self.assertEqual(L.relation('The president is Ann', matchers, most_specific=True),
                         ('P1308', 'president', 'ann'))

    def test_the_longer_founded_in_prompt_is_not_founded_by(self):
        matchers = L.matchers(INVENTORY)
        self.assertEqual(L.relation('Cessna was founded in the city of Wichita', matchers),
                         ('P740', 'cessna', 'wichita'))


class SupportTest(unittest.TestCase):
    def setUp(self):
        self.parsed = L.parse(CHUNK, L.matchers(INVENTORY))

    def test_forward_and_inverse_are_different_labels(self):
        self.assertEqual(L.support(fact('scientology', 'founded-by', 'L. Ron Hubbard'), self.parsed), {0: 'P112'})
        self.assertEqual(L.support(fact('L. Ron Hubbard', 'founder', 'Scientology'), self.parsed), {0: 'P112^-1'})

    def test_a_span_that_is_not_the_entity_is_unsupported(self):
        self.assertEqual(L.support(fact('france', 'capital', 'city of Paris'), self.parsed), {})


class LabelsTest(unittest.TestCase):
    def test_eligible_pairs_and_orientation_mixed(self):
        facts = [
            fact('scientology', 'founded-by', 'L. Ron Hubbard'),
            fact('ford motor company', 'founded-by', 'Henry Ford'),
            fact('amazon', 'founded-by', 'Jeff Bezos'),
            fact('france', 'capital', 'Paris'), fact('italy', 'capital', 'Rome'),
            fact('norway', 'capital', 'Oslo'),
            fact('paris', 'capital-city-of', 'France'), fact('rome', 'capital-city-of', 'Italy'),
            fact('oslo', 'capital-city-of', 'Norway'),
            fact('ford motor company', 'founder', 'Henry Ford'), fact('amazon', 'founder', 'Jeff Bezos'),
            fact('L. Ron Hubbard', 'founder', 'Scientology'),
        ]
        result = L.labels([{'chunk': 0, 'extracted': facts}], [CHUNK], INVENTORY)
        by = {p['name']: p for p in result['predicates']}
        self.assertEqual(by['founded-by']['label'], 'P112')
        self.assertEqual(by['capital']['label'], 'P36')
        self.assertEqual(by['capital-city-of']['label'], 'P36^-1')
        self.assertIsNone(by['founder']['label'])
        self.assertTrue(by['founder']['orientationMixed'])
        self.assertFalse(by['capital']['orientationMixed'])
        pairs = {(p['left'], p['right']): p['mustMerge'] for p in result['pairs']}
        self.assertEqual(pairs, {('capital', 'capital-city-of'): False, ('capital', 'founded-by'): False,
                                 ('capital-city-of', 'founded-by'): False})
        census = result['statements']
        self.assertEqual((census['matched'], census['unmatched'], census['ambiguous']), (7, 1, 0))
        self.assertEqual(census['byRelation']['P112'], 3)


class DisqualifierTest(unittest.TestCase):
    CHUNK = CHUNK + "8. Paris is a citizen of France.\n"

    def test_one_ambiguous_fact_is_the_only_disqualifier(self):
        facts = [fact('paris', 'capital-city-of', 'France'), fact('rome', 'capital-city-of', 'Italy'),
                 fact('oslo', 'capital-city-of', 'Norway')]
        clean = L.labels([{'chunk': 0, 'extracted': facts}], [CHUNK], INVENTORY)
        self.assertEqual(clean['predicates'][0]['label'], 'P36^-1')
        # The same facts against a chunk where Paris/France also states P27: that fact is ambiguous.
        mixed = L.labels([{'chunk': 0, 'extracted': facts + [fact('italy', 'capital-city-of', 'Rome')]}],
                         [self.CHUNK], INVENTORY)
        row = mixed['predicates'][0]
        self.assertEqual(row['ambiguousFacts'], 1)
        self.assertIsNone(row['label'])

    def test_fewer_than_three_statements_is_the_only_disqualifier(self):
        facts = [fact('france', 'capital', 'Paris'), fact('italy', 'capital', 'Rome')]
        result = L.labels([{'chunk': 0, 'extracted': facts}], [CHUNK], INVENTORY)
        self.assertEqual(result['predicates'][0]['observedLabels'], ['P36'])
        self.assertIsNone(result['predicates'][0]['label'])


class SymmetricTest(unittest.TestCase):
    def test_spouse_both_ways_is_mixed_but_not_asymmetric(self):
        inventory = dict(INVENTORY, P26=['{} is married to'])
        chunk = "0. Ann is married to Bob.\n1. Cy is married to Di.\n2. Ed is married to Flo.\n"
        facts = [fact('ann', 'married', 'Bob'), fact('di', 'married', 'Cy'), fact('ed', 'married', 'Flo')]
        row = L.labels([{'chunk': 0, 'extracted': facts}], [chunk], inventory)['predicates'][0]
        self.assertTrue(row['orientationMixed'])
        self.assertFalse(row['asymmetricMixed'])
        founder = L.labels([{'chunk': 0, 'extracted': [fact('scientology', 'x', 'L. Ron Hubbard'),
                                                        fact('L. Ron Hubbard', 'x', 'Scientology')]}],
                           [CHUNK], INVENTORY)['predicates'][0]
        self.assertTrue(founder['asymmetricMixed'])


if __name__ == '__main__':
    unittest.main()
