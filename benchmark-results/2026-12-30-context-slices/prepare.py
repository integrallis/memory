"""Pinned public occurrences and derivative citations; output stays outside Git."""
import hashlib
import json
import re
from datetime import datetime, timezone
from pathlib import Path

INPUTS = {
 'longmemeval-s.json':'d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442',
 'locomo10.json':'79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4',
 'longmemeval-index-expansion/merged_cache_turn-userfact_llama-3.1-8b-instruct_ICL.json':'0a98a789dd2dfe14a2768cee6dc0d9aa3ad0c86f45a2f7c62d0e91b42a92a4a6'}

def identity(*parts):
 return hashlib.sha256('\0'.join(map(str,parts)).encode()).hexdigest()[:32]

def stamp(text,pattern):
 return datetime.strptime(text,pattern).replace(tzinfo=timezone.utc).isoformat()

def load(root):
 data={}
 for name,digest in INPUTS.items():
  path=Path(root)/name
  with path.open('rb') as f:
   if hashlib.file_digest(f,'sha256').hexdigest()!=digest: raise ValueError('native hash changed: '+name)
  data[name]=json.loads(path.read_text())
 facts=data[list(INPUTS)[2]]; units=[]
 counts={'lmeScanned':125,'lmeWithoutGold':0,'locomoCategory5':0,'locomoWithoutGold':0,'unresolvedObservationCitations':0,'unresolvedQuestionCitations':0,'malformedFacts':0}
 for n,q in enumerate(data['longmemeval-s.json'][:125]):
  records=[]; gold=[]
  for i,(sid,date,turns) in enumerate(zip(q['haystack_session_ids'],q['haystack_dates'],q['haystack_sessions'],strict=True)):
   at=stamp(date,'%Y/%m/%d (%a) %H:%M')
   for j,t in enumerate(turns):
    rid=identity('lme',n,i,j)
    records.append({'id':rid,'type':'episodic','text':t['role']+': '+t['content'],'at':at,'sources':[rid]})
    if t.get('has_answer'): gold.append(rid)
    if t['role']!='user': continue
    value=facts.get(f'{sid}_{j+1}'.replace('answer_','').replace('noans_',''),[])
    if isinstance(value,str): value=[value]
    if not isinstance(value,list): counts['malformedFacts']+=1; continue
    for k,fact in enumerate(value):
     if not str(fact).strip(): continue
     records.append({'id':identity('lme-fact',n,i,j,k),'type':'semantic','text':str(fact),'at':at,'sources':[rid]})
  if not gold: counts['lmeWithoutGold']+=1; continue
  units.append({'dataset':'longmemeval','unitId':str(n),'records':records,'questions':[{'id':str(n),'text':q['question'],'gold':gold,'answer':str(q['answer']),'at':stamp(q['question_date'],'%Y/%m/%d (%a) %H:%M')}]})
 for n,u in enumerate(data['locomo10.json']):
  records=[]; lookup={}; dates={}; c=u['conversation']
  for key in sorted((k for k in c if re.fullmatch(r'session_\d+',k)),key=lambda k:int(k.split('_')[1])):
   at=stamp(c[key+'_date_time'],'%I:%M %p on %d %B, %Y'); dates[key]=at
   for j,t in enumerate(c[key]):
    rid=identity('locomo',n,key,j)
    if t['dia_id'] in lookup: raise ValueError('duplicate native dialogue ID')
    lookup[t['dia_id']]=rid
    text=t['speaker']+' said, "'+t['text']+'"'
    if t.get('blip_caption'): text+=' and shared '+t['blip_caption']
    records.append({'id':rid,'type':'episodic','text':text,'at':at,'sources':[rid]})
  def sources(raw,counter):
   result=[]
   for item in raw if isinstance(raw,list) else [raw]:
    for token in re.split(r'[,;\s]+',str(item).strip()):
     if not token: continue
     if token in lookup: result.append(lookup[token])
     else: counts[counter]+=1
   return list(dict.fromkeys(result))
  for key,speakers in u['observation'].items():
   for speaker,entries in speakers.items():
    for j,(text,cites) in enumerate(entries):
     records.append({'id':identity('locomo-fact',n,key,speaker,j),'type':'semantic','text':text,'at':dates[key.removesuffix('_observation')],'sources':sources(cites,'unresolvedObservationCitations')})
  questions=[]
  for i,q in enumerate(u['qa']):
   if q['category']==5: counts['locomoCategory5']+=1; continue
   gold=sources(q.get('evidence',[]),'unresolvedQuestionCitations')
   if not gold: counts['locomoWithoutGold']+=1; continue
   answer=str(q['answer'])
   if q['category']==3: answer=answer.split(';')[0].strip()
   questions.append({'id':str(i),'text':q['question'],'gold':gold,'answer':answer,'at':max(dates.values())})
  units.append({'dataset':'locomo','unitId':str(n),'records':records,'questions':questions})
 if len(units)!=129: raise ValueError('unit population changed')
 if sum(len(u['questions']) for u in units)!=1654: raise ValueError('question population changed')
 return units,counts

def write(root,path):
 units,counts=load(root)
 with Path(path).open('x') as f:
  for u in units: f.write(json.dumps(u,ensure_ascii=False,sort_keys=True)+'\n')
 return counts
