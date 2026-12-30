"""Native transcript conversion; only external output may contain dialogue."""
import hashlib
import json
import re
from datetime import datetime, timezone
from pathlib import Path

INPUTS = {'longmemeval-s.json':'d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442',
          'locomo10.json':'79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4'}


def identity(*parts):
    return hashlib.sha256('\0'.join(map(str,parts)).encode()).hexdigest()[:32]


def load(root):
    datasets={}
    for name,digest in INPUTS.items():
        data=(root/name).read_bytes()
        if hashlib.sha256(data).hexdigest()!=digest: raise ValueError('native hash changed')
        datasets[name]=json.loads(data)
    units=[]
    for n,q in enumerate(datasets['longmemeval-s.json'][:125]):
        sessions=[]
        for i,(sid,date,turns) in enumerate(zip(q['haystack_session_ids'],q['haystack_dates'],q['haystack_sessions'],strict=True)):
            at=datetime.strptime(date,'%Y/%m/%d (%a) %H:%M').replace(tzinfo=timezone.utc).isoformat()
            sessions.append({'id':identity('lme',n,i),'nativeId':sid,'at':at,
                'turns':[{'id':identity('lme',n,i,j),'text':t['content'],'role':t['role'].upper(),'speaker':t['role']} for j,t in enumerate(turns)]})
        units.append({'dataset':'longmemeval','unitId':str(n),'nativeId':q['question_id'],'sessions':sessions})
    for n,q in enumerate(datasets['locomo10.json']):
        sessions=[]; c=q['conversation']
        for i,key in enumerate(sorted((k for k in c if re.fullmatch(r'session_\d+',k)),key=lambda k:int(k.split('_')[1]))):
            at=datetime.strptime(c[key+'_date_time'],'%I:%M %p on %d %B, %Y').replace(tzinfo=timezone.utc).isoformat()
            sessions.append({'id':identity('locomo',n,i),'nativeId':key,'at':at,
                'turns':[{'id':identity('locomo',n,i,j),'text':t['text'],'role':'USER','speaker':t['speaker']} for j,t in enumerate(c[key])]})
        units.append({'dataset':'locomo','unitId':str(n),'nativeId':q['sample_id'],'sessions':sessions})
    if len(units)!=135: raise ValueError('unit population')
    return units


def write(root,output):
    units=load(root)
    with output.open('x') as f:
        for unit in units: f.write(json.dumps(unit,ensure_ascii=False,sort_keys=True)+'\n')
    return {dataset:{'units':len(part), 'sessions':sum(len(u['sessions']) for u in part),
            'turns':sum(len(s['turns']) for u in part for s in u['sessions'])}
            for dataset in ('longmemeval','locomo') for part in [[u for u in units if u['dataset']==dataset]]}
