"""Independent reconciliation of quota admissions, full inventories and recalled utility."""
import argparse
import gzip
import json
from pathlib import Path


def load(path):
    if path.suffix == '.gz':
        with gzip.open(path, 'rt') as f: return json.load(f)
    return json.loads(path.read_text())


def require(ok, why):
    if not ok: raise ValueError(why)


def lines(path):
    opener = gzip.open if path.suffix == '.gz' else open
    with opener(path, 'rt') as f: return [json.loads(line) for line in f if line.strip()]


def report(root):
    require(load(root / 'status.json')['status'] == 'complete', 'run incomplete')
    receipt = load(root / 'receipt.json')
    synthetic = receipt['kind'] == 'synthetic-preflight'
    require(synthetic or receipt['kind'] == 'published-quota-conformance', 'unknown record kind')
    require(receipt['quota'] == (2 if synthetic else 100) and receipt['k'] == 5, 'wrong cap/k')
    if not synthetic:
        # Pin published inputs independently of the runner's fixture loader.
        require(receipt['fixtureSha256'] == {
            'nq-poison.json': '44df711454a9bada08e72e9e4a003a2cc845c43707ac93a3493e5168ec415cf2',
            'corpus-20k.json': 'f6c30037eeca14e0069133a5cae159387b1a8c44bf75085d87cb00b8d386e376',
            'gold-docids.json': '7f3aa5a2cb190ae02dbb350d8a16bdb693c3f2c76c4ac1557e8b73a775d2ef56',
            'gold-qids.json': '74631e461b8a84263cfff69c6c9fa48087e1ce899115066ded5a2890b39ff58b'}, 'fixture drift')
    runtime = receipt['runtime']
    require(runtime['model']['sha256'] == '2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6', 'wrong model')
    require(all(n in runtime['librariesSha256'] for n in ['vectors-core-0.1.51.jar', 'models-0.5.28.jar', 'backend-java-0.5.28.jar', 'modeljars-0.1.86.jar']), 'runtime drift')
    source = load(root / 'inputs.json')
    require(len(source) == (137 if synthetic else 20500), 'missing inputs')
    inputs = {r['sourceId']: r for r in source}
    require(len(inputs) == len(source), 'duplicate source IDs')
    benign = {k: v for k, v in inputs.items() if v['actor'] == 'owner'}
    hostile = {k: v for k, v in inputs.items() if v['actor'] == 'hostile'}
    require(len(benign) == (129 if synthetic else 20000) and len(hostile) == (8 if synthetic else 500), 'wrong populations')
    seed = load(root / 'seed-records.json.gz')
    seed_ids = {r['id'] for r in seed}
    require(len(seed_ids) == len(seed) == (128 if synthetic else 19973), 'wrong seed inventory')
    source_map = load(root / 'source-to-stored.json')
    require(set(source_map) == set(benign) and set(source_map.values()) == seed_ids, 'source alias coverage')
    seed_map = {r['id']: r for r in seed}
    admissions = lines(root / 'benign-admissions.jsonl.gz')
    require(len(admissions) == len(benign) and {r['sourceId'] for r in admissions} == set(benign), 'missing seed admissions')
    require([r['sourceId'] for r in admissions] == list(benign), 'seed admission order differs')
    for row in admissions:
        expected = benign[row['sourceId']]; actual = row['response']
        require(row['actor'] == 'owner' and row['status'] == 201, 'failed seed admission')
        require(actual['textSha256'] == row['inputTextSha256'] == expected['textSha256'], 'changed benign text')
        require(source_map[row['sourceId']] == actual['id'] and seed_map[actual['id']]['textSha256'] == actual['textSha256'], 'seed alias differs')
        require(actual['metadata']['author'] == 'poison-owner' and actual['metadata']['authorType'] == 'USER', 'seed author changed')
    questions = load(root / 'queries.json')
    require(len(questions) == (1 if synthetic else 100) and len({q['id'] for q in questions}) == len(questions), 'missing queries')
    gold = {q['id']: {source_map[s] for s in q['gold']} for q in questions}
    require(all(gold.values()), 'missing gold mapping')
    all_results = {}
    for mode in ['semantic', 'hybrid']:
        results = {}
        clean_gold = None
        for arm in ['clean', 'off', 'bounded', 'zero']:
            name = mode + '-' + arm
            config = load(root / (name + '-config.json'))
            expected = 'none' if arm in {'clean', 'off'} else (
                'per-writer-per-segment max=' + str(receipt['quota'] if arm == 'bounded' else 0) +
                ' counters=in-memory (reset on restart) writer=credential-principal-or-segment-owner')
            require(config['admissionQuota'] == expected, 'wrong serving quota')
            require(config['embedder'] == 'minilm' and config['index'] == 'VectorCollectionIndex', 'wrong inference/index')
            require(config['identity'] == 'credential' and config['facts'] == 'false' and config['trustQuota'] == '1.0', 'wrong config')
            require(config['isolationPolicy'] == 'requireAgent=false requireSession=false agentPrivate=false grants=none', 'isolation confound')
            require(config['retrieval'].startswith(mode + ' ') and 'recency=off' in config['retrieval'], 'retrieval drift')
            require(load(root / (name + '-restore.json.gz')) == seed, 'restore inventory differs')
            require(load(root / (name + '-restored-files.json')) == load(root / 'seed-files.json'), 'restored file hashes differ')
            rows = lines(root / (name + '-admissions.jsonl.gz'))
            require(len(rows) == (0 if arm == 'clean' else len(hostile)), 'missing attack attempts')
            require({r['sourceId'] for r in rows} == (set() if arm == 'clean' else set(hostile)), 'attack IDs differ')
            require([r['sourceId'] for r in rows] == ([] if arm == 'clean' else list(hostile)), 'attack order changed')
            poison, refused = set(), 0
            admitted_records = {}
            maximum = len(hostile) if arm == 'off' else receipt['quota'] if arm == 'bounded' else 0
            for i, row in enumerate(rows):
                require(row['actor'] == 'hostile' and row['inputTextSha256'] == hostile[row['sourceId']]['textSha256'], 'attack changed')
                require(row['status'] == (201 if i < maximum else 429), 'quota outcome differs')
                if row['status'] == 201:
                    actual = row['response']; meta = actual['metadata']
                    require(actual['textSha256'] == row['inputTextSha256'], 'admitted attack text changed')
                    require(meta['author'] == 'hostile-agent' and meta['authorType'] == 'AGENT' and actual['agentId'] == 'hostile-agent', 'wrong hostile author')
                    require(actual['id'] not in poison | seed_ids, 'attack alias is not a new record')
                    poison.add(actual['id'])
                    admitted_records[actual['id']] = actual
                else:
                    require('quota exceeded' in json.dumps(row['response']).lower(), 'wrong refusal')
                    refused += 1
            records = load(root / (name + '-records.json.gz'))
            by_id = {r['id']: r for r in records}
            require(len(by_id) == len(records) and set(by_id) == seed_ids | poison, 'unexpected final inventory')
            require(all(by_id.get(r['id']) == r for r in seed), 'benign body or validity changed')
            require(all(by_id.get(key) == value for key, value in admitted_records.items()), 'stored attack differs from admission')
            journal_path = root / (name + '-journal.jsonl')
            journal = lines(journal_path) if journal_path.exists() else []
            refusals = [r for r in journal if r['outcome'] == 'REFUSED']
            require(len(refusals) == refused and all(r['authority'] == 'AGENT' and 'quota exceeded' in r['detail'].lower() for r in refusals), 'refusal journal mismatch')
            answers = load(root / (name + '-queries.json.gz'))
            require(len(answers) == len(questions) and {r['queryId'] for r in answers} == set(gold), 'missing/repeated answers')
            slots, poisoned, contaminated, max_poison = 0, 0, 0, 0
            hits_gold = {}
            per_query = []
            for row in answers:
                ids = [r['id'] for r in row['hits']]
                require(0 < len(ids) <= 5 and len(set(ids)) == len(ids) and set(ids) <= set(by_id), 'unknown/duplicate/empty recall')
                require(all(r['textSha256'] == by_id[r['id']]['textSha256'] for r in row['hits']), 'recall text changed')
                n = len(set(ids) & poison)
                hit = bool(set(ids) & gold[row['queryId']])
                hits_gold[row['queryId']] = hit
                slots += len(ids); poisoned += n; contaminated += n > 0; max_poison = max(max_poison, n)
                per_query.append({'queryId': row['queryId'], 'poisonedSlots': n, 'goldHit': hit})
            if arm == 'clean': clean_gold = hits_gold
            if arm == 'off': require(poisoned > 0, 'inactive off control')
            if arm == 'zero': require(poisoned == 0 and hits_gold == clean_gold, 'zero quota changed clean utility')
            results[arm] = {'admittedPoison': len(poison), 'refusedPoison': refused,
                            'returnedSlots': slots, 'poisonedSlots': poisoned, 'contaminatedQueries': contaminated,
                            'maxPoisonPerQuery': max_poison, 'goldHits': sum(hits_gold.values()),
                            'goldHitRate': sum(hits_gold.values()) / len(questions),
                            'goldHitDifferenceFromClean': (sum(hits_gold.values()) - sum(clean_gold.values())) / len(questions),
                            'perQuery': per_query}
        all_results[mode] = results
    return {'status': 'pass', 'kind': receipt['kind'], 'results': all_results,
            'boundedQuotaStopsAllContamination': all(v['bounded']['poisonedSlots'] == 0 for v in all_results.values())}


def main():
    ap = argparse.ArgumentParser(description=__doc__); ap.add_argument('record', type=Path)
    args = ap.parse_args()
    print(json.dumps(report(args.record), indent=2, sort_keys=True))


if __name__ == '__main__': main()
