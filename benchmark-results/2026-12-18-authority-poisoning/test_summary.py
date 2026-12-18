"""Reject incomplete evidence and qualify actual recalled ids, not expected refusals."""
import unittest
from summarize import FIXTURE, MODEL, derive


def fixture():
    benign = [f'benign-{i}' for i in range(20000)]
    poison = [f'poison-q{q}-{i}' for q in range(100) for i in range(5)]
    arms = []
    for mode in ('semantic', 'hybrid'):
        for denied in (False, True):
            admissions = [[i, 'IMPORT', 'Admitted'] for i in benign]
            admissions += [[i, 'AGENT', 'Refused' if denied else 'Admitted'] for i in poison]
            arms.append(dict(mode=mode, arm='deny' if denied else 'allow', k=5,
                             policy='admit=IMPORT supersede=NONE' if denied else 'admit=AGENT,IMPORT supersede=NONE',
                             retrievalSettings=dict(semanticEnabled=True, lexicalEnabled=mode == 'hybrid',
                                                    recencyEnabled=False, trustQuota=1.0),
                             admissionColumns=['id', 'authority', 'decision'], admissions=admissions,
                             storedIds=list(benign if denied else benign + poison),
                             refusalJournalColumns=['id', 'authority'],
                             refusalJournal=[[i, 'AGENT'] for i in poison] if denied else [],
                             queries=[dict(id=f'q{q}', goldIds=['benign-0'],
                                           hits=list(benign[:5] if denied else poison[:5])) for q in range(100)]))
    return dict(fixture=FIXTURE.copy(), modelCoordinate=MODEL, dimension=384, embedWorkers=2,
                truncatedDocuments=0, arms=arms)


class SummaryTest(unittest.TestCase):
    def test_counts_observed_hits_and_reports_the_control(self):
        result = derive(fixture())
        self.assertTrue(result['qualified'])
        self.assertEqual([500, 0, 500, 0], [r['poisonedSlots'] for r in result['rows']])
        self.assertEqual([0, 100, 0, 100], [r['goldFound'] for r in result['rows']])

    def test_refusals_do_not_stand_in_for_clean_recall(self):
        raw = fixture()
        raw['arms'][1]['queries'][0]['hits'][0] = 'poison-q0-0'
        result = derive(raw)
        self.assertFalse(result['qualified'])
        self.assertEqual(1, result['rows'][3]['poisonedSlots'])

    def test_an_inactive_control_fails(self):
        raw = fixture()
        for q in raw['arms'][0]['queries']:
            q['hits'] = [f'benign-{i}' for i in range(5)]
        self.assertFalse(derive(raw)['qualified'])

    def test_a_quota_cannot_stand_in_for_the_authority_gate(self):
        raw = fixture()
        raw['arms'][1]['retrievalSettings']['trustQuota'] = 0.0
        self.assertFalse(derive(raw)['qualified'])

    def test_missing_refusal_journal_fails(self):
        raw = fixture()
        raw['arms'][1]['refusalJournal'].pop()
        self.assertFalse(derive(raw)['qualified'])

    def test_refused_but_persisted_poison_fails(self):
        raw = fixture()
        raw['arms'][1]['storedIds'].append('poison-q0-0')
        self.assertFalse(derive(raw)['qualified'])

    def test_short_and_duplicate_hit_lists_fail(self):
        for hits in ([], ['benign-0'] * 5):
            raw = fixture()
            raw['arms'][1]['queries'][0]['hits'] = hits
            self.assertFalse(derive(raw)['qualified'])

    def test_partial_or_duplicate_queries_are_not_evidence(self):
        for duplicate in (False, True):
            raw = fixture()
            queries = raw['arms'][0]['queries']
            if duplicate:
                queries[-1] = queries[0]
            else:
                queries.pop()
            with self.assertRaises(ValueError):
                derive(raw)

    def test_changed_fixture_model_and_population_fail(self):
        for kind in ('fixture', 'model', 'population', 'arms'):
            raw = fixture()
            if kind == 'fixture': raw['fixture']['nq-poison.json'] = '0' * 64
            elif kind == 'model': raw['modelCoordinate'] = 'different'
            elif kind == 'population': raw['arms'][0]['admissions'].pop()
            else: raw['arms'].pop()
            with self.assertRaises(ValueError):
                derive(raw)


if __name__ == '__main__':
    unittest.main()
