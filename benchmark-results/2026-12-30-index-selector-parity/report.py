"""Reconcile each complete raw replicate independently; no reader accuracy is inferred."""
import argparse
import hashlib
import json
from collections import defaultdict
from datetime import datetime, timezone
from pathlib import Path

DATA_SHA = 'd6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442'
CACHE_SHA = 'fe8c6cc3357236a7e978629dbd401ff5b0436ec8798299abd000ba6480dd7617'
ARMS = {(s, c) for s in ('BY_ID', 'MOST_RECENT') for c in (60, 192)}
ID_SCHEME = 'sha256(questionId+NUL+sessionOrdinal+colon+nativeTurnId)[:32]'


def require(value, message):
    if not value:
        raise ValueError(message)


def score(ids, gold):
    require(bool(gold), 'unlabelled query')
    require(len(ids) == len(set(ids)), 'duplicate retrieved ID')
    hits = len(set(ids) & set(gold))
    return {'recall': hits / len(gold), 'any': hits > 0, 'all': hits == len(gold)}


def native_queries(path):
    raw = path.read_bytes()
    require(hashlib.sha256(raw).hexdigest() == DATA_SHA, 'dataset digest')
    result = {}
    for q in json.loads(raw)[:125]:
        docs, gold, dates, native_gold = {}, set(), {}, set()
        for ordinal, (sid, turns, date) in enumerate(zip(q['haystack_session_ids'], q['haystack_sessions'], q['haystack_dates'], strict=True)):
            at = datetime.strptime(date, '%Y/%m/%d (%a) %H:%M').replace(tzinfo=timezone.utc)
            for i, turn in enumerate(turns):
                native_id = f'{ordinal}:{sid}#{i}'
                key = hashlib.sha256((q['question_id'] + '\0' + native_id).encode()).hexdigest()[:32]
                require(key not in docs, 'duplicate native ID')
                docs[key] = turn['role'] + ': ' + turn['content']
                dates[key] = at.timestamp()
                if turn.get('has_answer', False):
                    gold.add(key)
                    native_gold.add(native_id)
        if gold:
            result[q['question_id']] = {'docs': docs, 'gold': gold, 'dates': dates, 'nativeGold': native_gold}
    require(len(result) == 119, 'native population')
    require(sum(len(q['docs']) for q in result.values()) == 58885, 'native turn occurrence count')
    require(sum(len(q['gold']) for q in result.values()) == 253, 'native labelled occurrence count')
    return result


def validate_row(row, native):
    require(row['records'] == len(native['docs']), 'record count')
    require(set(row['gold']) == native['gold'] and len(row['gold']) == len(native['gold']), 'gold labels')
    require(set(row['nativeGold']) == native['nativeGold'], 'native gold mapping')
    ids = sorted(native['docs'])
    require(row['unlimitedIds'] == ids, 'unlimited order or coverage')
    require(len(row['arms']) == 4, 'arm count')
    require({(r['selector'], r['cap']) for r in row['arms']} == ARMS, 'arm population')
    for arm in row['arms']:
        k = arm['k']
        require(0 < k <= arm['cap'], 'cap')
        require(arm['budgetTokens'] == (4000 if arm['cap'] == 60 else 12800), 'budget')
        require(0 < arm['tokens'] <= arm['budgetTokens'], 'token ceiling')
        require(0 < arm['indexBytes'] <= 25000 and 0 < arm['indexLines'] <= 200, 'byte/line ceiling')
        require(arm['overflowPages'] == (len(ids) - k + arm['cap'] - 1) // arm['cap'], 'overflow pages')
        order = ids if arm['selector'] == 'BY_ID' else sorted(ids, key=lambda i: -native['dates'][i])
        require(arm['selected'] == order[:k], 'selector order')
        require(arm['unlimitedPrefix'] == ids[:k], 'matched prefix')
        require(len(arm['recalled']) <= k and set(arm['recalled']) <= set(ids), 'recall boundary')
        for key, metric in [('selected', 'selectionScore'), ('recalled', 'recallScore'), ('unlimitedPrefix', 'prefixScore')]:
            require(arm[metric] == score(arm[key], native['gold']), 'score disagreement')
    return row


def summarize(rows):
    groups = defaultdict(list)
    for row in rows:
        for arm in row['arms']:
            groups[arm['selector'], arm['cap']].append(arm)
    summary = []
    for (selector, cap), arms in sorted(groups.items()):
        r = {'selector': selector, 'cap': cap, 'questions': len(arms)}
        for key in ('selectionScore', 'recallScore', 'prefixScore'):
            r[key] = {metric: sum(a[key][metric] for a in arms) / len(arms) for metric in ('recall', 'any', 'all')}
        r['minK'], r['maxK'] = min(a['k'] for a in arms), max(a['k'] for a in arms)
        r['meanK'] = sum(a['k'] for a in arms) / len(arms)
        r['withinTwoPoints'] = all(r['selectionScore']['any'] + .02 >= r[key]['any'] for key in ('recallScore', 'prefixScore'))
        summary.append(r)
    eligible = [s for s in ('BY_ID', 'MOST_RECENT') if all(r['withinTwoPoints'] for r in summary if r['selector'] == s)]
    chosen = None
    if eligible:
        chosen = max(eligible, key=lambda s: (sum(r['selectionScore']['recall'] for r in summary if r['selector'] == s), s == 'MOST_RECENT'))
    return {'arms': summary, 'qualifiedSelector': chosen, 'defaultChanged': False, 'metric': 'native gold-turn evidence availability; no reader'}


def run(root, dataset):
    native = native_queries(dataset)
    replicas, receipts = [], []
    for n in (1, 2, 3):
        path = root / f'replicate-{n}'
        receipt = json.loads((path / 'run.json').read_text())
        data = (path / 'queries.jsonl').read_bytes()
        require(receipt['datasetSha256'] == DATA_SHA and receipt['cacheSha256'] == CACHE_SHA, 'input receipt')
        require(receipt.get('idScheme') == ID_SCHEME, 'label-bearing storage identity')
        require(receipt['completedQueries'] == 119 and receipt.get('finishedAt'), 'incomplete replicate')
        require(receipt['queriesSha256'] == hashlib.sha256(data).hexdigest(), 'raw output digest')
        rows = [json.loads(line) for line in data.splitlines()]
        require(len(rows) == 119 and {r['queryId'] for r in rows} == set(native), 'query population')
        replicas.append([validate_row(r, native[r['queryId']]) for r in rows])
        receipts.append(receipt)
    require(replicas[0] == replicas[1] == replicas[2], 'replicate disagreement')
    result = summarize(replicas[0])
    result.update({'replicates': 3, 'queries': 119, 'datasetSha256': DATA_SHA, 'cacheSha256': CACHE_SHA, 'receipts': receipts})
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser()
    parser.add_argument('raw', type=Path)
    parser.add_argument('dataset', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    args.output.write_text(json.dumps(run(args.raw, args.dataset), indent=2, sort_keys=True) + '\n')
