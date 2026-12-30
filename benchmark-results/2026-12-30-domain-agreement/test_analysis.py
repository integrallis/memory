import unittest
from analysis import labels, oracle, score

PATTERNS = [(r'^(.+?) was born in (.+)$', 1, 'birth', 2),
            (r'^(.+?) died in (.+)$', 1, 'death', 2)]


def fact(subject, predicate, obj):
    return dict(subject=subject, predicate=predicate, object=obj, singleValued=True)


class DomainAnalysisTest(unittest.TestCase):
    def test_labels_use_source_relations_not_predicate_names(self):
        chunks = ['1. Ada was born in Paris. 2. Bea was born in Rome. 3. Cal died in Paris.']
        rows = [dict(chunk=0, extracted=[fact('Ada', 'died', 'Paris'), fact('Bea', 'born', 'Rome'),
                                          fact('Cal', 'birthplace', 'Paris')])]
        result = labels(rows, chunks, PATTERNS, minimum=1)
        by_name = {p['name']: p['label'] for p in result['predicates']}
        self.assertEqual(by_name, {'died': 'birth', 'born': 'birth', 'birthplace': 'death'})
        self.assertEqual(sum(p['mustMerge'] for p in result['pairs']), 1)
        self.assertEqual(len(result['pairs']), 3)

    def test_ambiguous_and_unmatched_sources_cannot_mint_positive_labels(self):
        chunks = ['1. Ada was born in Paris. 2. Ada died in Paris.']
        result = labels([dict(chunk=0, extracted=[fact('Ada', 'relation', 'Paris'),
                                                 fact('Nobody', 'made-up', 'Rome')])], chunks, PATTERNS, minimum=1)
        self.assertEqual(result['pairs'], [])
        self.assertEqual(result['coverage']['ambiguousFacts'], 1)
        self.assertEqual(result['coverage']['unsupportedFacts'], 1)

    def test_overlap_copies_do_not_count_as_independent_source_evidence(self):
        text = '1. Ada was born in Paris.'
        rows = [dict(chunk=i, extracted=[fact('Ada', 'born', 'Paris')]) for i in range(3)]
        result = labels(rows, [text] * 3, PATTERNS)
        self.assertEqual(result['predicates'][0]['sourceStatements'], 1)
        self.assertIsNone(result['predicates'][0]['label'])

    def test_transitive_fusions_are_counted_even_when_the_direct_edge_is_absent(self):
        facts = [fact('s', 'a', 'one'), fact('s', 'b', 'one'), fact('s', 'b', 'two'),
                 fact('s', 'c', 'two')]
        plan = oracle(facts, .5)
        self.assertNotIn(['a', 'c'], plan['edges'])
        self.assertEqual(plan['components'], [['a', 'b', 'c']])
        result = score([dict(left='a', right='b', mustMerge=True),
                        dict(left='a', right='c', mustMerge=False)], plan)
        self.assertEqual(result['mustMergeRecall'], 1)
        self.assertEqual(result['forbiddenFusions'], 1)
        self.assertFalse(result['pass'])

    def test_empty_positive_population_is_insufficient(self):
        result = score([dict(left='a', right='c', mustMerge=False)], oracle([], .5))
        self.assertIsNone(result['mustMergeRecall'])
        self.assertFalse(result['pass'])

    def test_production_domains_keep_punctuation_and_case_fold_only(self):
        plan = oracle([fact('s', 'a', ' New-York '), fact('s', 'b', 'new york'),
                       fact('s', 'c', 'NEW-YORK')], 1)
        self.assertEqual(plan['components'], [['a', 'c']])

    def test_missing_chunks_and_blank_claims_fail(self):
        with self.assertRaises(ValueError): labels([dict(chunk=2, extracted=[])], [''], PATTERNS)
        with self.assertRaises(ValueError): labels([dict(chunk=0, extracted=[fact('a', '', 'b')])], [''], PATTERNS)
        for threshold in [-.1, 1.1, float('nan')]:
            with self.assertRaises(ValueError): oracle([], threshold)


if __name__ == '__main__':
    unittest.main()
