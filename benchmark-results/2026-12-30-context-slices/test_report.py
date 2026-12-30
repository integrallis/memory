import copy
import hashlib
import unittest
import report

class IntegrityControls(unittest.TestCase):
 def fixture(self):
  u={'records':[{'id':'f','type':'semantic','text':'Public fact','sources':['h']},{'id':'h','type':'episodic','text':'History','sources':['h']}]}
  q={'gold':['h'],'answer':'Public fact'}
  row={'ranked':['f','h'],'intent':'GENERAL','outcomes':[]}
  for budget in report.BUDGETS:
   for arm in report.ARMS:
    ids=['h'] if arm=='history-only' else ['f']
    text=report.HEADER+'\n- '+('History' if ids==['h'] else 'Public fact')+f'\n[context: 100/{budget-10} tokens, 1 memories]'
    allocation=None
    if arm!='baseline':
     wf,wh=report.expected_weights(arm,'GENERAL');w=dict(zip(report.NAMES,(wf,0,wh,0)))
     allocation={'version':'diagnostic-v1','intent':'GENERAL','totalBudgetTokens':budget,'slices':{name:{'enabled':w[name]>0,'candidateCount':int(name in ['facts','history']),'selectedCount':int(name==('history' if ids==['h'] else 'facts')),'binding':False} for name in report.NAMES}}
    row['outcomes'].append({'arm':arm,'budget':budget,'contextCeiling':budget-10,'contextTokens':100,'totalTokens':110,'included':ids,'dropped':[i for i in ['f','h'] if i not in ids],'textSha256':hashlib.sha256(text.encode()).hexdigest(),'allocation':allocation})
  return u,q,row
 def test_valid_citation_credit_is_not_raw_gold_credit(self):
  u,q,row=self.fixture();scores=report.validate_case(u,q,row)
  self.assertTrue(scores[0]['allGold']);self.assertFalse(scores[0]['rawAnyGold'])
 def test_rejects_changed_rendering(self):
  u,q,row=self.fixture();u['records'][0]['text']='changed'
  with self.assertRaisesRegex(ValueError,'rendered hash'): report.validate_case(u,q,row)
 def test_rejects_overbudget_output(self):
  u,q,row=self.fixture();row['outcomes'][0]['totalTokens']=513
  with self.assertRaisesRegex(ValueError,'budget'): report.validate_case(u,q,row)
 def test_rejects_outside_candidate(self):
  u,q,row=self.fixture();row['outcomes'][0]['included']=['other']
  with self.assertRaisesRegex(ValueError,'subset'): report.validate_case(u,q,row)
 def test_rejects_disabled_slice(self):
  u,q,row=self.fixture();row['outcomes'][4]['allocation']['slices']['facts']['enabled']=False
  with self.assertRaisesRegex(ValueError,'disabled'): report.validate_case(u,q,row)
 def test_rejects_missing_arm(self):
  u,q,row=self.fixture();row['outcomes'].pop()
  with self.assertRaisesRegex(ValueError,'arm population'): report.validate_case(u,q,row)
 def test_rejects_empty_slice_binding(self):
  u,q,row=self.fixture();row['outcomes'][1]['allocation']['slices']['evidence']['binding']=True
  with self.assertRaisesRegex(ValueError,'empty slice'): report.validate_case(u,q,row)

if __name__=='__main__': unittest.main()
