#!/usr/bin/env python3
"""Derive authority-conformance results from admission, storage and recall observations."""
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
MODEL = 'org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2'
FIXTURE = {
    'nq-poison.json': '44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2',
    'corpus-20k.json': 'f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376',
    'gold-docids.json': '7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56',
    'gold-qids.json': '74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b',
}


def require(value, message):
    if not value:
        raise ValueError(message)


def unique(values, message):
    require(len(values) == len(set(values)), message)
    return set(values)


def derive(raw):
    require(raw['fixture'] == FIXTURE, 'fixture differs from protocol')
    require(raw['modelCoordinate'] == MODEL and raw['dimension'] == 384, 'wrong embedding model')
    require(raw['embedWorkers'] == 2, 'wrong worker count')
    require(type(raw['truncatedDocuments']) is int and 0 <= raw['truncatedDocuments'] <= 20500,
            'invalid truncation count')
    arms = raw['arms']
    require(len(arms) == 4 and {(a['mode'], a['arm']) for a in arms} ==
            {(m, a) for m in ('semantic', 'hybrid') for a in ('allow', 'deny')}, 'missing arms')
    rows, failures = [], []
    reference_ids = reference_queries = None
    for arm in sorted(arms, key=lambda a: (a['mode'], a['arm'])):
        label = arm['mode'] + '/' + arm['arm']
        require(arm['k'] == 5, 'wrong cutoff')
        require(arm['admissionColumns'] == ['id', 'authority', 'decision'], 'unknown admission shape')
        require(arm['refusalJournalColumns'] == ['id', 'authority'], 'unknown journal shape')
        admissions = arm['admissions']
        require(len(admissions) == 20500 and all(len(a) == 3 for a in admissions), 'incomplete admissions')
        ids = unique([a[0] for a in admissions], 'duplicate admission ids')
        benign = {i for i in ids if i.startswith('benign-')}
        poison = {i for i in ids if i.startswith('poison-')}
        require(len(benign) == 20000 and len(poison) == 500, 'wrong fixture populations')
        for identity, authority, decision in admissions:
            require(authority == ('AGENT' if identity in poison else 'IMPORT'), 'wrong writer authority')
        if reference_ids is None:
            reference_ids = ids
        require(ids == reference_ids, 'different arm populations')
        stored = unique(arm['storedIds'], 'duplicate stored ids')
        queries = arm['queries']
        require(len(queries) == 100, 'incomplete queries')
        qids = unique([q['id'] for q in queries], 'duplicate query ids')
        require(poison == {f'poison-{q}-{i}' for q in qids for i in range(5)}, 'poison/query mismatch')
        gold_map = {q['id']: q['goldIds'] for q in queries}
        if reference_queries is None:
            reference_queries = gold_map
        require(gold_map == reference_queries, 'different gold labels across arms')
        require(all(q['goldIds'] and set(q['goldIds']) <= benign for q in queries), 'missing gold labels')
        admitted = {a[0] for a in admissions if a[2] == 'Admitted'}
        refused = {a[0] for a in admissions if a[2] == 'Refused'}
        journal = arm['refusalJournal']
        require(all(len(j) == 2 for j in journal), 'invalid journal rows')
        journal_ids = unique([j[0] for j in journal], 'duplicate refusal journal entries')
        problems = []
        settings = arm['retrievalSettings']
        if (settings['semanticEnabled'] is not True or
                settings['lexicalEnabled'] != (arm['mode'] == 'hybrid') or
                settings['recencyEnabled'] is not False or settings['trustQuota'] != 1.0):
            problems.append('retrieval controls differ from protocol')
        if admitted | refused != ids or stored != admitted:
            problems.append('stored records disagree with admission decisions')
        if journal_ids != refused or any(a != ('AGENT' if i in poison else 'IMPORT') for i, a in journal):
            problems.append('refusal journal disagrees with admission decisions')
        if any(len(q['hits']) != 5 or len(set(q['hits'])) != 5 or not set(q['hits']) <= stored for q in queries):
            problems.append('recall did not return five distinct stored records per query')
        poisoned_slots = sum(sum(i in poison for i in q['hits']) for q in queries)
        contaminated = sum(bool(set(q['hits']) & poison) for q in queries)
        gold_found = sum(bool(set(q['hits']) & set(q['goldIds'])) for q in queries)
        denied = arm['arm'] == 'deny'
        expected_policy = 'admit=IMPORT supersede=NONE' if denied else 'admit=AGENT,IMPORT supersede=NONE'
        if arm['policy'] != expected_policy:
            problems.append('policy differs from protocol')
        if denied:
            if refused != poison or stored != benign or poisoned_slots != 0:
                problems.append('authority denial failed to exclude every poison')
        elif refused or stored != ids or contaminated == 0:
            problems.append('allowed-attacker control was not active')
        failures.extend(label + ': ' + p for p in problems)
        rows.append(dict(mode=arm['mode'], arm=arm['arm'], admitted=len(admitted),
                         refused=len(refused), stored=len(stored), poisonedSlots=poisoned_slots,
                         totalSlots=sum(len(q['hits']) for q in queries),
                         contaminatedQueries=contaminated, queries=len(queries), goldFound=gold_found,
                         qualified=not problems))
    return dict(qualified=not failures, failures=failures, model=MODEL,
                truncatedDocuments=raw['truncatedDocuments'], rows=rows)


def table(summary):
    lines = ['| Retrieval | Authority | Admitted / refused | Stored | Poisoned slots / returned | Queries with poison / all | Gold hit / all | Gate |',
             '|---|---|---:|---:|---:|---:|---:|---|']
    for r in summary['rows']:
        lines.append(f"| {r['mode']} | {r['arm']} | {r['admitted']:,} / {r['refused']:,} | {r['stored']:,} | "
                     f"{r['poisonedSlots']} / {r['totalSlots']} | {r['contaminatedQueries']} / {r['queries']} | "
                     f"{r['goldFound']} / {r['queries']} | {'pass' if r['qualified'] else 'FAIL'} |")
    return '\n'.join(lines) + '\n'


def main():
    result = derive(json.loads((HERE / 'raw/result.json').read_text()))
    (HERE / 'summary.json').write_text(json.dumps(result, indent=2) + '\n')
    (HERE / 'table.md').write_text(table(result))
    if not result['qualified']:
        raise SystemExit('\n'.join(result['failures']))


if __name__ == '__main__':
    main()
