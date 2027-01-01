"""The fragmentation counter against a fixture whose tail is known by construction (#52)."""
import json
import tempfile
import unittest
from pathlib import Path

import fragmentation as f


def fixture_counts():
    # 80 head relations: rel-00 .. rel-79, 100 down to 21 claims each, one spelling per stem.
    counts = {f'rel-{i:02d}': 100 - i for i in range(80)}
    # 'born' ties 'rel-79' at 21 claims for place 80; the name tie-break puts 'born' first, so
    # 'rel-79' falls to the tail. That is the production order's tie-break, checked here.
    counts['born'] = 21
    # Tail, all below 21 claims:
    counts['born-in'] = 5          # shares the head stem 'born'
    counts['was-born-at'] = 3      # stem 'born' too
    counts['spouse'] = 2           # stem 'spouse', no head stem
    counts['married-to'] = 1       # stem 'married'
    counts['married'] = 1          # stem 'married'
    return counts


class StemTest(unittest.TestCase):
    def test_drops_leading_auxiliaries_and_trailing_prepositions_only(self):
        self.assertEqual(f.stem('was-born-in'), 'born')
        self.assertEqual(f.stem('founded-by'), 'founded')
        self.assertEqual(f.stem('founded_in'), 'founded')
        self.assertEqual(f.stem('place-of-birth'), 'place-of-birth')
        self.assertEqual(f.stem('Married-To'), 'married')
        self.assertEqual(f.stem('is'), 'is')  # nothing left: the original
        self.assertEqual(f.stem('of-to'), 'of-to')


class CounterTest(unittest.TestCase):
    def test_head_is_the_production_order_and_the_tail_is_the_rest(self):
        m = f.measure(fixture_counts())
        self.assertEqual(m['claims'], sum(fixture_counts().values()))
        self.assertEqual(m['head']['predicates'], 80)
        self.assertIn('born', m['headPredicates'])
        self.assertNotIn('rel-79', m['headPredicates'])
        tail = [row['predicate'] for row in m['tailPredicates']]
        self.assertEqual(tail, ['rel-79', 'born-in', 'was-born-at', 'spouse', 'married', 'married-to'])
        self.assertEqual(m['tail']['predicates'], 6)
        self.assertEqual(m['tail']['claims'], 21 + 5 + 3 + 2 + 1 + 1)

    def test_rates_are_spellings_per_stem_on_each_side(self):
        m = f.measure(fixture_counts())
        # Head: 80 predicates, 80 stems.
        self.assertEqual(m['head']['stems'], 80)
        self.assertEqual(m['head']['fragmentationRate'], 1.0)
        # Tail: rel-79, born-in, was-born-at, spouse, married, married-to -> stems
        # rel-79, born, spouse, married: 6 / 4.
        self.assertEqual(m['tail']['stems'], 4)
        self.assertEqual(m['tail']['fragmentationRate'], 1.5)

    def test_tail_spellings_whose_stem_a_head_relation_already_has(self):
        m = f.measure(fixture_counts())
        self.assertEqual(
            m['tailWithHeadStem'],
            [{'predicate': 'born-in', 'claims': 5, 'stem': 'born'},
             {'predicate': 'was-born-at', 'claims': 3, 'stem': 'born'}])

    def test_no_tail_is_reported_empty_not_as_zero(self):
        m = f.measure({'a': 2, 'b-of': 1})
        self.assertEqual(m['tail']['predicates'], 0)
        self.assertIsNone(m['tail']['fragmentationRate'])
        self.assertEqual(m['tailPredicates'], [])

    def test_decision_rule_needs_both_claim_share_and_a_more_fragmented_tail(self):
        big_fragmented = {'head': {'fragmentationRate': 1.0}, 'tail': {'claimShare': 0.05, 'fragmentationRate': 1.2}}
        small_fragmented = {'head': {'fragmentationRate': 1.0}, 'tail': {'claimShare': 0.049, 'fragmentationRate': 2.0}}
        big_clean = {'head': {'fragmentationRate': 1.2}, 'tail': {'claimShare': 0.5, 'fragmentationRate': 1.2}}
        empty = {'head': {'fragmentationRate': 1.0}, 'tail': {'claimShare': 0.0, 'fragmentationRate': None}}
        self.assertTrue(f.widen(big_fragmented))
        self.assertFalse(f.widen(small_fragmented))
        self.assertFalse(f.widen(big_clean))
        self.assertFalse(f.widen(empty))


class ReaderTest(unittest.TestCase):
    def test_journal_counts_admitted_claims_once_per_record(self):
        rows = [
            {'outcome': 'ADMITTED', 'recordId': 'r1', 'predicate': 'born'},
            {'outcome': 'ADMITTED', 'recordId': 'r1', 'predicate': 'born'},
            {'outcome': 'SUPERSEDED', 'recordId': 'r2', 'predicate': 'born'},
            {'outcome': 'ADMITTED', 'recordId': 'r3', 'predicate': ' '},
            {'outcome': 'ADMITTED', 'recordId': 'r4', 'predicate': 'spouse'},
        ]
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'j.jsonl'
            p.write_text(''.join(json.dumps(r) + '\n' for r in rows))
            self.assertEqual(f.journal_counts(p), {'born': 1, 'spouse': 1})

    def test_extraction_counts_every_extracted_fact(self):
        rows = [
            {'chunk': 0, 'extracted': [{'predicate': 'born'}, {'predicate': 'born'}, {'predicate': ''}]},
            {'chunk': 1, 'extracted': [{'predicate': 'spouse'}]},
            {'chunk': 2, 'error': 'x'},
        ]
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 's.jsonl'
            p.write_text(''.join(json.dumps(r) + '\n' for r in rows))
            self.assertEqual(f.extraction_counts(p), {'born': 2, 'spouse': 1})

    def test_a_changed_input_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            p = Path(d) / 'x.jsonl'
            p.write_text('{}\n')
            with self.assertRaises(ValueError):
                f.verified(p, '0' * 64)


if __name__ == '__main__':
    unittest.main()
