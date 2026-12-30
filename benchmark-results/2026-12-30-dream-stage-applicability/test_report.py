import copy
import unittest
from report import ARMS, native_records, validate, summarize


def fixture():
    unit={'dataset':'control','unitId':'0','sessions':[{'id':'s','at':'2023-01-01T00:00:00+00:00',
        'turns':[{'id':i,'text':'Same text.','role':'USER','speaker':'u'} for i in ('a','b')]}]}
    records=native_records(unit)
    row={'dataset':'control','unitId':'0','records':list(records.values()),
        'transcripts':[{'id':'s','turns':2,'hash':'f'*64}],
        'arms':[{'stages':arm,'proposalId':'c'*64,'changes':[]} for arm in ARMS]}
    row['arms'][1]['changes']=[{'stage':'duplicate-merge','operation':'SUPERSEDE','authority':'CONSOLIDATION',
        'target':'b','survivor':'a','record':None,
        'inputs':[{'record':i,'hash':records[i]['contentHash']} for i in ('a','b')]}]
    return row,unit


class ProposalRecordTest(unittest.TestCase):
    def test_proposals_are_counted_by_stage_with_off_control(self):
        row,unit=fixture();validate(row,unit)
        arms=summarize([row])['arms']
        self.assertEqual(next(a['counts']['changes'] for a in arms if a['arm']=='duplicate-merge'),1)
        self.assertEqual(next(a['counts']['changes'] for a in arms if a['arm']=='off'),0)

    def test_missing_occurrences_or_wrong_citation_hash_are_refused(self):
        row,unit=fixture()
        bad=copy.deepcopy(row);bad['records'].pop()
        with self.assertRaises(ValueError):validate(bad,unit)
        bad=copy.deepcopy(row);bad['arms'][1]['changes'][0]['inputs'][0]['hash']='wrong'
        with self.assertRaises(ValueError):validate(bad,unit)

    def test_wrong_stage_operation_or_identity_delta_is_refused(self):
        row,unit=fixture()
        for field,value in [('operation','DELETE'),('stage','verification-backfill'),('authority','HUMAN')]:
            bad=copy.deepcopy(row);bad['arms'][1]['changes'][0][field]=value
            with self.assertRaises(ValueError):validate(bad,unit)
        bad=copy.deepcopy(row);bad['arms'][0]['changes']=bad['arms'][1]['changes']
        with self.assertRaises(ValueError):validate(bad,unit)


if __name__=='__main__':unittest.main()
