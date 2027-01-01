"""The fragmentation counter against a fixture whose tail is known by construction (#52)."""
import hashlib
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
        self.assertEqual(f.stem('is-located-in'), 'located')
        self.assertEqual(f.stem('has-child'), 'child')
        self.assertEqual(f.stem('spouse-of'), 'spouse')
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
    JOURNAL = [
        {'outcome': 'ADMITTED', 'recordId': 'r1', 'predicate': 'born'},
        {'outcome': 'ADMITTED', 'recordId': 'r1', 'predicate': 'born'},
        {'outcome': 'SUPERSEDED', 'recordId': 'r2', 'predicate': 'born'},
        {'outcome': 'NEAR_DUPLICATE', 'recordId': 'r5', 'predicate': 'spouse'},
        {'outcome': 'SUPERSESSION_REFUSED', 'recordId': 'r6', 'predicate': 'born'},
        {'outcome': 'POSSIBLE_UPDATE', 'recordId': 'r7', 'predicate': 'born'},
        {'outcome': 'EXACT_DUPLICATE', 'recordId': 'r8', 'predicate': 'born'},
        {'outcome': 'RETIRED', 'recordId': 'r1', 'predicate': 'born'},
        {'outcome': 'ADMITTED', 'recordId': 'r3', 'predicate': ' '},
        {'outcome': 'ADMITTED', 'recordId': 'r4', 'predicate': ' spouse '},
    ]

    def journal(self, d):
        p = Path(d) / 'j.jsonl'
        p.write_text(''.join(json.dumps(r) + '\n' for r in self.JOURNAL))
        return p

    def test_the_frozen_reading_counts_admitted_rows_once_per_record(self):
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(f.journal_counts(self.journal(d), f.FROZEN_OUTCOMES), {'born': 1, 'spouse': 1})

    def test_amendment_a1_counts_every_outcome_that_stores_the_claim_under_its_own_id(self):
        # SUPERSEDED, NEAR_DUPLICATE, SUPERSESSION_REFUSED and POSSIBLE_UPDATE each store the
        # candidate; EXACT_DUPLICATE does not, and RETIRED is a later decision about r1.
        with tempfile.TemporaryDirectory() as d:
            self.assertEqual(f.journal_counts(self.journal(d), f.STORED_OUTCOMES), {'born': 4, 'spouse': 2})

    def test_extraction_counts_every_extracted_fact(self):
        rows = [
            {'chunk': 0, 'extracted': [{'predicate': 'born'}, {'predicate': ' born '}, {'predicate': ''}, {'predicate': ' '}]},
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


class RunTest(unittest.TestCase):
    """run() over pinned inputs: per-cohort decisions and the aggregate, under both readings."""

    def write(self, d, name, rows):
        p = Path(d) / name
        p.write_text(''.join(json.dumps(r) + '\n' for r in rows))
        return name, hashlib.sha256(p.read_bytes()).hexdigest()

    def test_one_widening_cohort_decides_widen_and_a_sha_mismatch_is_refused(self):
        # 100 head relations of 10 claims each, then 20 tail spellings of 'born' with 5 each:
        # tail share 100/1100 > 5%, tail 20 spellings over 1 stem against a head of 1.0.
        wide = [{'chunk': 0, 'extracted': [{'predicate': f'rel-{i:03d}'} for i in range(100) for _ in range(10)]
                 + [{'predicate': 'born-' + p} for p in ['in', 'at', 'on', 'of', 'to', 'by', 'for', 'from', 'with', 'as']
                    for _ in range(5)]
                 + [{'predicate': 'was-born-' + p} for p in ['in', 'at', 'on', 'of', 'to', 'by', 'for', 'from', 'with', 'as']
                    for _ in range(5)]}]
        narrow = [{'chunk': 0, 'extracted': [{'predicate': 'a'}, {'predicate': 'b'}]}]
        with tempfile.TemporaryDirectory() as d:
            pinned = dict([self.write(d, 'wide.jsonl', wide), self.write(d, 'narrow.jsonl', narrow)])
            names = {'wide.jsonl': 's1-w', 'narrow.jsonl': 's1-n'}
            original = f.cohort_name
            f.cohort_name = names.get
            try:
                result = f.run(d, pinned)
                self.assertEqual([c['widen'] for c in result['cohorts']], [True, False])
                self.assertEqual(result['decision'], 'widen')
                self.assertEqual(result['decisionA1'], 'widen')
                only_narrow = f.run(d, {'narrow.jsonl': pinned['narrow.jsonl']})
                self.assertEqual(only_narrow['decision'], 'do not widen on this evidence')
                with self.assertRaises(ValueError):
                    f.run(d, {'narrow.jsonl': '0' * 64})
            finally:
                f.cohort_name = original

    def test_the_journal_cohort_is_reported_under_both_readings(self):
        rows = [{'outcome': 'ADMITTED', 'recordId': 'r1', 'predicate': 'born'},
                {'outcome': 'SUPERSEDED', 'recordId': 'r2', 'predicate': 'spouse'}]
        with tempfile.TemporaryDirectory() as d:
            name, sha = self.write(d, 'a11_journal_recovered.jsonl', rows)
            result = f.run(d, {name: sha})
        readings = {c['reading']: c for c in result['cohorts']}
        self.assertEqual(set(readings), {'frozen', 'A1'})
        self.assertEqual((readings['frozen']['claims'], readings['frozen']['predicates']), (1, 1))
        self.assertEqual((readings['A1']['claims'], readings['A1']['predicates']), (2, 2))


class ReadingsDisagreeTest(unittest.TestCase):
    write = RunTest.write

    def test_the_a1_decision_is_taken_over_the_a1_rows(self):
        # ADMITTED rows alone: 100 relations, no tail. The SUPERSEDED rows add 20 spellings of
        # 'born' holding 100 of 1,100 claims, which widen under A1 only.
        rows = [{'outcome': 'ADMITTED', 'recordId': f'a{i}-{j}', 'predicate': f'rel-{i:03d}'}
                for i in range(100) for j in range(10)]
        rows += [{'outcome': 'SUPERSEDED', 'recordId': f's{p}{aux}{k}', 'predicate': aux + 'born-' + p}
                 for p in ['in', 'at', 'on', 'of', 'to', 'by', 'for', 'from', 'with', 'as']
                 for aux in ['', 'was-'] for k in range(5)]
        with tempfile.TemporaryDirectory() as d:
            name, sha = self.write(d, 'a11_journal_recovered.jsonl', rows)
            result = f.run(d, {name: sha})
        self.assertEqual(result['decision'], 'do not widen on this evidence')
        self.assertEqual(result['decisionA1'], 'widen')


if __name__ == '__main__':
    unittest.main()
