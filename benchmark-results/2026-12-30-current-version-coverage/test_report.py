import copy
import unittest
from report import validate, summarize, render, sha


def fixture():
    native = {'oldId': 'old', 'newId': 'new', 'oldTextSha256': 'a'*64, 'newTextSha256': 'b'*64, 'oldText': 'Old claim.', 'newText': 'Corrected claim.'}
    row = dict(dataset='control', caseId=1, baselineValid=True, successorDelivered=True, annotationCorrect=True, **native)
    row['arms'] = []
    for enabled in (False, True):
        row['arms'].append({'enabled':enabled, 'served':['old','new'] if enabled else ['old'],
            'metadata':[{'currentVersion':'new'},{'currentVersionOf':'old'}] if enabled else [{}],
            'packing':[dict(budget=b,tokens=100,included=['old'],dropped=['new'] if enabled else [],
                historicalOnly=True,missingSuccessorFlag=enabled,unflaggedHistorical=not enabled,
                pair=False,empty=False,annotationCorrect=True,textSha256='c'*64) for b in (128,512)]})
    for arm in row['arms']:
        for p in arm['packing']:
            p['textSha256']=sha(render(p,arm['enabled'],native))
    return row,native


class ReconciliationTest(unittest.TestCase):
    def test_explicit_flag_is_accepted_without_claiming_pair_delivery(self):
        row,native=fixture()
        validate(row,native)
        result=summarize([row])
        self.assertTrue(result['componentGatePassed'])
        self.assertTrue(all(a['pair']==0 for a in result['arms']))

    def test_unflagged_history_and_budget_overflow_fail_gate(self):
        for variant in ('missing','budget'):
            row,native=fixture()
            p=row['arms'][1]['packing'][0]
            if variant=='missing':
                p.update(missingSuccessorFlag=False,unflaggedHistorical=True,annotationCorrect=False)
            else:
                p['tokens']=129
            self.assertFalse(summarize([row])['componentGatePassed'])

    def test_misreported_ids_and_outcomes_are_refused(self):
        row,native=fixture()
        for key,value in [('oldId','other'),('baselineValid',False),('successorDelivered',False),('annotationCorrect',False)]:
            changed=copy.deepcopy(row);changed[key]=value
            with self.assertRaises(ValueError): validate(changed,native)
        row['arms'][1]['packing'][0]['dropped']=[]
        with self.assertRaises(ValueError): validate(row,native)


if __name__=='__main__': unittest.main()
