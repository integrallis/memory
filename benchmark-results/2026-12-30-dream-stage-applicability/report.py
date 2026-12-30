"""Reconcile native occurrence coverage, proposal provenance and operation counts."""
import hashlib
import json
from collections import Counter, defaultdict
from datetime import datetime
from pathlib import Path
from prepare import load

STAGES=['duplicate-merge','stale-invalidation','verification-backfill','pattern-notes']
ARMS=[[], *[[s] for s in STAGES], STAGES]


def require(value,message):
    if not value: raise ValueError(message)


def sha(text): return hashlib.sha256(text.encode()).hexdigest()


def content_hash(unit,text,kind,metadata):
    fields=['dream-stage-bench\x1f'+unit['dataset']+'-'+unit['unitId'],kind,text]
    for key,value in sorted(metadata.items()): fields.extend([key,value])
    return sha('\x1f'.join(fields))


def native_records(unit):
    result={}
    for session in unit['sessions']:
        for turn in session['turns']:
            require(turn['id'] not in result,'duplicate native occurrence')
            at=datetime.fromisoformat(session['at']).isoformat(timespec='seconds').replace('+00:00','Z')
            meta={'nativeRole':turn['role'],'nativeSpeaker':turn['speaker']}
            result[turn['id']]={'id':turn['id'],'session':session['id'],'at':at,'textSha256':sha(turn['text']),
                'role':turn['role'],'speakerSha256':sha(turn['speaker']),
                'contentHash':content_hash(unit,turn['text'],'episodic',meta)}
    return result


def validate(row,unit):
    require((row['dataset'],row['unitId'])==(unit['dataset'],unit['unitId']),'unit identity')
    records=native_records(unit)
    require(row['records']==[records[k] for k in sorted(records)],'native record coverage/hash')
    sessions={s['id']:s for s in unit['sessions']}
    turns={t['id']:t for s in unit['sessions'] for t in s['turns']}
    require([(t['id'],t['turns']) for t in row['transcripts']]==[(s['id'],len(s['turns'])) for s in unit['sessions']],'native transcript coverage')
    require([a['stages'] for a in row['arms']]==ARMS,'arm population')
    require(not row['arms'][0]['changes'],'identity changed input')
    for arm in row['arms']:
        require(len(arm['proposalId'])==64,'proposal identity')
        for change in arm['changes']:
            stage=change['stage']; op=change['operation']
            require(stage in arm['stages'] and change['authority']=='CONSOLIDATION','stage attribution/authority')
            require(op==dict(zip(STAGES,['SUPERSEDE','INVALIDATE','VERIFY','ADD']))[stage],'stage operation')
            target,survivor=change['target'],change['survivor']
            require((target in records) if op!='ADD' else target is None,'target')
            require(change['inputs'],'uncited change')
            for citation in change['inputs']:
                if 'record' in citation:
                    require(citation['record'] in records and citation['hash']==records[citation['record']]['contentHash'],'record citation')
                else:
                    require(citation['session'] in sessions and 0<=citation['from']<citation['to']<=len(sessions[citation['session']]['turns']),'transcript span')
            if stage=='duplicate-merge':
                require(survivor in records and records[target]['session']==records[survivor]['session'],'duplicate survivor scope')
                require(turns[target]['text']==turns[survivor]['text'],'duplicate text')
            else: require(survivor is None,'unexpected survivor')
            replacement=change['record']
            if op!='ADD': require(replacement is None,'unexpected replacement')
            else:
                meta=replacement['metadata']; source=meta['dreaming.patternOf']
                require(source in records and set(meta)=={'derivedFrom','dreaming.patternOf'},'pattern provenance')
                require(turns[source]['text'].strip(),'blank pattern source')
                sids=meta['derivedFrom'].split(',')
                require(sids==sorted(set(sids)) and len(sids)>=2 and set(sids)<=set(sessions),'pattern session set')
                require(all(any(turns[source]['text'] in t['text'] for t in sessions[s]['turns']) for s in sids),'pattern recurrence')
                text=f"Recurs across {len(sids)} sessions ({','.join(sids)}) from {source}: {turns[source]['text']}"
                require(replacement['id']=='pattern-'+sha(source+''.join('\x1f'+s for s in sids))[:32],'pattern ID')
                require(replacement['textSha256']==sha(text) and replacement['characters']==len(text.encode('utf-16-le'))//2,'pattern text')
                require(replacement['contentHash']==content_hash(unit,text,'semantic',meta),'pattern content hash')
    return row


def summarize(rows):
    totals=defaultdict(Counter)
    for row in rows:
        for arm in row['arms']:
            key=row['dataset'],','.join(arm['stages']) or 'off';c=totals[key]
            c['units']+=1;c['records']+=len(row['records']);c['transcripts']+=len(row['transcripts'])
            c['unitsWithChanges']+=bool(arm['changes']);c['changes']+=len(arm['changes'])
            for change in arm['changes']:
                c['stage:'+change['stage']]+=1;c['operation:'+change['operation']]+=1
                c['replacementCharacters']+=(change['record'] or {}).get('characters',0)
    return {'arms':[dict(dataset=d,arm=a,counts=dict(c)) for (d,a),c in sorted(totals.items())],
            'metric':'proposed operations on raw transcript-shaped snapshots; no application or reader',
            'defaultChanged':False}


def run(root,dataset):
    units=load(dataset)
    expected_prepared=sha(''.join(json.dumps(u,ensure_ascii=False,sort_keys=True)+'\n' for u in units))
    native={(u['dataset'],u['unitId']):u for u in units}
    replicas=[];receipts=[]
    for n in (1,2,3):
        directory=root/f'replicate-{n}';receipt=json.loads((directory/'run.json').read_text());raw=(directory/'units.jsonl').read_bytes()
        require(receipt['preparedSha256']==expected_prepared,'prepared native hash')
        require(receipt['completedUnits']==135 and receipt['finishedAt'],'incomplete replicate')
        require(receipt['unitsSha256']==hashlib.sha256(raw).hexdigest(),'raw digest')
        rows=[json.loads(line) for line in raw.splitlines()]
        require(len(rows)==len(native) and {(r['dataset'],r['unitId']) for r in rows}==set(native),'unit population')
        replicas.append([validate(row,native[row['dataset'],row['unitId']]) for row in rows]);receipts.append(receipt)
    require(replicas[0]==replicas[1]==replicas[2],'replicate disagreement')
    return summarize(replicas[0]) | {'receipts':receipts,'replicates':3}
