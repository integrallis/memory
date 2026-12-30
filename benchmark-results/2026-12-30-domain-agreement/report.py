"""Reconstruct labels and score every production plan against the independent oracle."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
from analysis import labels, oracle, patterns_from, require, score

RECORD = Path(__file__).resolve().parent
REPO = RECORD.parents[1]


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def report(root):
    require(json.loads((root / 'status.json').read_text())['status'] == 'complete', 'incomplete attempt')
    receipt = json.loads((root / 'receipt.json').read_text())
    require(receipt['kind'] == 'retrospective-domain-screen', 'functional data cannot qualify')
    for field, name in [('protocolSha256', 'PROTOCOL.md'), ('inputsSha256', 'inputs.json'),
                        ('probeSha256', 'DomainProbe.java'), ('analysisSha256', 'analysis.py')]:
        require(receipt[field] == sha(RECORD / name), 'instrument/protocol changed')
    pins = json.loads((RECORD / 'inputs.json').read_text())
    with gzip.open(root / 'source-chunks.json.gz', 'rb') as source:
        raw = source.read()
    require(hashlib.sha256(raw).hexdigest() == pins['chunkSha256'], 'source corpus differs')
    chunks = [text for c in json.loads(raw)['contexts'] for text in c['chunks']]
    parser = RECORD / 'source-ground-truth.py'
    require(sha(parser) == pins['parserSha256'], 'source parser differs')
    expected = []
    for name, digest in pins['artifacts'].items():
        path = REPO / name
        require(sha(path) == digest, 'frozen extraction changed')
        expected.append(dict(name=name, **labels([json.loads(s) for s in path.read_text().splitlines()], chunks, patterns_from(parser))))
    require(expected == json.loads((root / 'labels.json').read_text()), 'labels/claims were changed')
    observed = json.loads((root / 'plans.json').read_text())
    require([r['name'] for r in observed] == list(pins['artifacts']), 'missing/extra/reordered model cohort')
    results = []
    for case, actual in zip(expected, observed):
        require(actual['recordCount'] == len(case['claims']) and actual['offEmpty'] and actual['stateUnchanged'],
                'production control or state mismatch')
        require([r['threshold'] for r in actual['plans']] == [i / 20 for i in range(21)], 'sweep coverage differs')
        require(len({p['fingerprint'] for p in actual['plans']}) == 1, 'preview fingerprint changed')
        grid = []
        for plan in actual['plans']:
            independent = oracle(case['claims'], plan['threshold'])
            require({k: sorted(v) for k, v in actual['domains'].items()} == independent['domains'], 'object domains differ')
            require(sorted(sorted(c) for c in plan['components']) == independent['components'], 'production/oracle components differ')
            metric = score(case['pairs'], independent)
            direct = {tuple(edge) for edge in independent['edges']}
            metric['directForbiddenEdges'] = sum(not p['mustMerge'] and (p['left'], p['right']) in direct for p in case['pairs'])
            grid.append(dict(threshold=plan['threshold'], **metric))
        results.append({'name': case['name'], 'coverage': case['coverage'], 'thresholds': grid,
                        'passingThresholds': [r['threshold'] for r in grid if r['pass']]})
    return {'kind': 'retrospective safety screen; not extraction quality or a default recommendation', 'models': results}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('root', type=Path)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    args.output.write_text(json.dumps(report(args.root), indent=2, sort_keys=True) + '\n')
