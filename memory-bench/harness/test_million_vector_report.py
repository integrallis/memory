import copy
import json
import tempfile
import unittest
from pathlib import Path
import million_vector_report as m


def observations():
    return [{'query': q, 'k': k, 'searchNanos': 1000 + q,
             'hits': [{'id': f'gist-{i:07d}', 'score': 1 - i / 100} for i in range(k)]}
            for q in range(2) for k in (10, 40)]


class MillionVectorReportTest(unittest.TestCase):
    def load(self, rows):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'queries.jsonl'
            path.write_text(''.join(json.dumps(r) + '\n' for r in rows))
            return m.load_queries(path, 2, 64)

    def test_full_native_query_cutoff_population_is_required(self):
        self.assertEqual(len(self.load(observations())), 4)
        for rows in [observations()[:-1], observations() + observations()[:1], observations()[::-1]]:
            with self.assertRaises(ValueError): self.load(rows)

    def test_duplicate_unknown_unsorted_and_nonfinite_hits_are_refused(self):
        for mutation in ['duplicate', 'unknown', 'unsorted', 'nonfinite', 'time']:
            rows = copy.deepcopy(observations())
            if mutation == 'duplicate': rows[0]['hits'][1]['id'] = rows[0]['hits'][0]['id']
            if mutation == 'unknown': rows[0]['hits'][0]['id'] = 'gist-9999999'
            if mutation == 'unsorted': rows[0]['hits'].reverse()
            if mutation == 'nonfinite': rows[0]['hits'][0]['score'] = float('nan')
            if mutation == 'time': rows[0]['searchNanos'] = 0
            with self.subTest(mutation=mutation), self.assertRaises(ValueError): self.load(rows)

    def test_recall_counts_actual_missing_ids_at_each_cutoff(self):
        exact = self.load(observations())
        rows = copy.deepcopy(observations())
        rows[0]['hits'][-1]['id'] = 'gist-0000063'
        approximate = self.load(rows)
        ten = m.compare(exact, approximate, 10)
        forty = m.compare(exact, approximate, 40)
        self.assertEqual(ten['meanRecall'], 0.95)
        self.assertEqual(ten['worstRecall'], 0.9)
        self.assertEqual(ten['perfectQueries'], 1)
        self.assertEqual(forty['meanRecall'], 1)
        self.assertFalse(ten['atLeast0_99'])
        self.assertTrue(forty['atLeast0_995'])
