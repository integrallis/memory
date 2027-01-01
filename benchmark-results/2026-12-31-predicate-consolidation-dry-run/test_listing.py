"""The dry-run listing against a fixture plan set whose numbers are known (#54)."""
import gzip
import hashlib
import json
import tempfile
import unittest
from pathlib import Path

import listing


def plan(threshold, merges):
    return {
        'threshold': threshold, 'planId': 'pc-x', 'fingerprint': 'f',
        'components': [], 'merges': merges,
        'moves': [{'recordId': '1:1', 'subject': 's', 'from': m['members'][1]['predicate'], 'to': m['target']} for m in merges],
        'newlyFiring': [{}] * (2 * len(merges)), 'stoppedFiring': [{}] * len(merges),
        'totals': {'claims': 10, 'predicatesBefore': 4, 'predicatesAfter': 4 - len(merges),
                   'keysBefore': 9, 'keysAfter': 9 - len(merges), 'skippedUnderReview': 0}}


MERGE = {'target': 'a', 'members': [{'predicate': 'a', 'claims': 3, 'subjects': 2},
                                    {'predicate': 'b', 'claims': 1, 'subjects': 1}],
         'signalEdges': ['a -> b', 'b -> a'], 'sharedSubjects': 1, 'keysBefore': 3, 'keysAfter': 2}


def write(root, plans, summary):
    attempt = root / 'published-1'
    attempt.mkdir()
    data = gzip.compress(json.dumps(plans).encode())
    (attempt / 'plans.json.gz').write_bytes(data)
    labels = gzip.compress(json.dumps(FIXTURE_LABELS).encode())
    (attempt / 'labels.json.gz').write_bytes(labels)
    (attempt / 'manifest.json').write_text(json.dumps({'plans.json.gz': hashlib.sha256(data).hexdigest(),
                                                       'labels.json.gz': hashlib.sha256(labels).hexdigest()}))
    (root / 'summary.json').write_text(json.dumps(summary))
    return root


# Both members of this one carry a label, so it is fully screened.
SCREENED = {'target': 'a', 'members': [{'predicate': 'a', 'claims': 3, 'subjects': 2},
                                       {'predicate': 'c', 'claims': 2, 'subjects': 2}],
            'signalEdges': ['a -> c', 'c -> a'], 'sharedSubjects': 0, 'keysBefore': 4, 'keysAfter': 4}

FIXTURE_PLANS = [{'name': 'x/modeljars_org.modeljars.huggingface_o.m-1b-gguf.q4_1.jsonl',
                  'plans': [plan(0.0, [MERGE]), plan(1.0, [SCREENED])]}]
# 'a' carries a source relation label; 'b' is outside the label set.
FIXTURE_LABELS = [{'name': FIXTURE_PLANS[0]['name'],
                   'predicates': [{'name': 'a', 'label': 'religion'}, {'name': 'b', 'label': None}, {'name': 'c', 'label': 'religion'}]}]
FIXTURE_SUMMARY = {'models': [{'name': FIXTURE_PLANS[0]['name'], 'thresholds': [
    {'threshold': 0.0, 'forbiddenFusions': 2, 'mustMergeRecall': 1.0, 'mustMergePairs': 1, 'mustNotMergePairs': 3},
    {'threshold': 1.0, 'forbiddenFusions': 0, 'mustMergeRecall': 0.0, 'mustMergePairs': 1, 'mustNotMergePairs': 3}]}]}


class ListingTest(unittest.TestCase):
    def test_rows_carry_the_plan_totals_and_the_screen_beside_them(self):
        with tempfile.TemporaryDirectory() as d:
            rows = listing.rows(write(Path(d), FIXTURE_PLANS, FIXTURE_SUMMARY))
        self.assertEqual(len(rows), 2)
        first = rows[0]
        self.assertEqual(first['cohort'], 'm-1b')
        self.assertEqual((first['merges'], first['moves'], first['newlyFiring'], first['stoppedFiring']), (1, 1, 2, 1))
        self.assertEqual((first['predicatesBefore'], first['predicatesAfter']), (4, 3))
        self.assertEqual((first['keysBefore'], first['keysAfter']), (9, 8))
        self.assertEqual((first['forbiddenFusions'], first['mustMergeRecall']), (2, 1.0))
        self.assertEqual(first['mergeList'], ['a <- a [religion] (3 claims, 2 subjects), b [unlabelled] (1 claims, 1 subjects); 1 shared subjects; keys 3 -> 2'])
        self.assertEqual(first['mergesWithUnlabelledMember'], 1)
        self.assertEqual(first['movesOfUnlabelledPredicate'], 1)
        self.assertEqual(rows[1]['mergesWithUnlabelledMember'], 0)
        self.assertEqual(rows[1]['movesOfUnlabelledPredicate'], 0)
        self.assertEqual(rows[1]['merges'], 1)
        self.assertEqual(rows[1]['mergeList'], ['a <- a [religion] (3 claims, 2 subjects), c [religion] (2 claims, 2 subjects); 0 shared subjects; keys 4 -> 4'])

    def test_a_changed_plans_file_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            root = write(Path(d), FIXTURE_PLANS, FIXTURE_SUMMARY)
            (root / 'published-1' / 'plans.json.gz').write_bytes(gzip.compress(b'[]'))
            with self.assertRaises(ValueError):
                listing.rows(root)

    def test_a_changed_labels_file_is_refused(self):
        with tempfile.TemporaryDirectory() as d:
            root = write(Path(d), FIXTURE_PLANS, FIXTURE_SUMMARY)
            (root / 'published-1' / 'labels.json.gz').write_bytes(gzip.compress(b'[]'))
            with self.assertRaises(ValueError):
                listing.rows(root)

    def test_a_screen_row_missing_for_a_plan_is_refused(self):
        summary = json.loads(json.dumps(FIXTURE_SUMMARY))
        summary['models'][0]['thresholds'].pop()
        with tempfile.TemporaryDirectory() as d:
            with self.assertRaises(ValueError):
                listing.rows(write(Path(d), FIXTURE_PLANS, summary))


if __name__ == '__main__':
    unittest.main()
