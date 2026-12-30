"""Synthetic integrity controls only; not qualification data."""
import copy
import unittest
import uuid
import report


class IntegrityControls(unittest.TestCase):
    def fixture(self):
        records = [dict(id='long', text='Heading\n' + 'source ' * 2000, summary='brief source',
                        model='fixture', prompt='v1', sourceHash=report.digest('Heading\n' + 'source ' * 2000), at='2026-01-01T00:00:00+00:00'),
                   dict(id='short', text='small source', summary='', model='', prompt='',
                        sourceHash=report.digest('small source'), at='2026-01-01T00:00:00+00:00')]
        byid = {r['id']: r for r in records}
        row = dict(ranked=['long', 'short'], outcomes=[])
        for budget in report.BUDGETS:
            for arm in report.ARMS:
                window = str(uuid.uuid4()) if arm.endswith('+expand') else None
                entries = report.choose(row['ranked'], byid, arm, budget, window)
                text = report.render(entries, byid, window)
                expansions = []
                for e in entries:
                    if window and e['tier'] != 'full':
                        r = byid[e['id']]
                        response = '[episodic] ' + r['text'] + '\nrecorded 2026-01-01T00:00:00Z'
                        expansions.append(dict(id=r['id'], textSha256=report.digest(response), sourceHash=r['sourceHash'],
                                               characters=report.characters(response), estimatedTokens=report.estimate(response), actualTokens=100))
                row['outcomes'].append(dict(arm=arm, budget=budget, windowId=window, entries=entries,
                                           dropped=[rid for rid in row['ranked'] if rid not in {e['id'] for e in entries}],
                                           textSha256=report.digest(text), characters=report.characters(text), estimatedTokens=report.estimate(text),
                                           actualTokens=50, expansions=expansions, expansionTokens=100*len(expansions),
                                           expansionEstimatedTokens=sum(e['estimatedTokens'] for e in expansions)))
        return dict(records=records), dict(gold=['long'], answer='source'), row

    def test_full_summary_and_expansion_credit_stay_distinct(self):
        u,q,r = self.fixture()
        values = report.validate(u,q,r,set())
        self.assertFalse(values[0]['anyCitation'])
        self.assertTrue(values[2]['anyCitation'])
        self.assertFalse(values[2]['fullAnyBefore'])
        self.assertFalse(values[2]['fullAnyAfter'])
        self.assertTrue(values[3]['fullAnyAfter'])
        self.assertGreater(values[3]['totalActualTokens'], values[2]['totalActualTokens'])

    def test_tampering_is_refused(self):
        changes = [('tier selection', lambda r: r['outcomes'][0]['entries'][0].update(tier='pointer')),
                   ('rendered digest', lambda r: r['outcomes'][0].update(textSha256='0'*64)),
                   ('estimator budget', lambda r: r['outcomes'][0].update(estimatedTokens=513)),
                   ('expansion choice', lambda r: r['outcomes'][3]['expansions'][0].update(id='short')),
                   ('expanded source identity', lambda r: r['outcomes'][3]['expansions'][0].update(sourceHash='0'*64)),
                   ('issued window identity', lambda r: r['outcomes'][3].update(windowId=r['outcomes'][1]['windowId'])),
                   ('actual-token sum', lambda r: r['outcomes'][3].update(expansionTokens=101)),
                   ('arm population', lambda r: r['outcomes'].pop()),
                   ('candidate identity', lambda r: r['ranked'].append('foreign'))]
        for message, change in changes:
            with self.subTest(message=message):
                u,q,r=self.fixture();change(r)
                with self.assertRaisesRegex(ValueError,message): report.validate(u,q,r,set())

    def test_java_unicode_title_and_utf16_estimator(self):
        self.assertEqual(report.title('\t\n  '+ '🚎'*81+'  '), '🚎'*80+'…')
        self.assertEqual(report.title('\u00a0name'), '\u00a0name')
        self.assertEqual(report.estimate('🚎a🚎'),2)
        self.assertEqual(report.title('\r\n  \r\n'), '')

    def test_window_randomness_is_excluded_only_from_semantic_agreement(self):
        _,_,row=self.fixture();other=copy.deepcopy(row)
        for out in other['outcomes']:
            if out['windowId']: out['windowId']=str(uuid.uuid4())
            out['textSha256']='other';out['actualTokens']+=1
        self.assertEqual(report.semantic(row),report.semantic(other))
        other['outcomes'][0]['estimatedTokens']+=1
        self.assertNotEqual(report.semantic(row),report.semantic(other))


if __name__ == '__main__': unittest.main()
