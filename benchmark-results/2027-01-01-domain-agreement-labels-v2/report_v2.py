"""Re-score #812's retained plans under labels from MQuAKE's published templates (#53). PROTOCOL.md."""
import gzip
import hashlib
import importlib.util
import json
import sys
from pathlib import Path

import labels_v2 as L

RECORD = Path(__file__).resolve().parent
RESULTS = RECORD.parent


def _load(name, path):
    spec = importlib.util.spec_from_file_location(name, path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


# The v1 reporter imports its labeller by module name.
sys.path.insert(0, str(RESULTS / '2027-01-01-domain-agreement-labels'))
V1 = _load('report_v1', RESULTS / '2027-01-01-domain-agreement-labels' / 'report.py')


def report():
    return {'method': 'PROTOCOL.md (frozen) and its amendment A1 (most specific prompt wins, post hoc)',
            'frozen': arm(False), 'amendmentA1': arm(True)}


def arm(most_specific):
    pins = V1.pinned()
    old = V1.analysis()
    raw = gzip.open(V1.SOURCE / 'published-1' / 'source-chunks.json.gz', 'rb').read()
    if hashlib.sha256(raw).hexdigest() != pins['chunkSha256']:
        raise ValueError('source corpus differs')
    chunks = [text for c in json.loads(raw)['contexts'] for text in c['chunks']]
    inventory = json.loads((RECORD / 'mquake-relations.json').read_text())
    patterns = old.patterns_from(V1.SOURCE / 'source-ground-truth.py')
    plans = json.loads(gzip.decompress((V1.SOURCE / 'published-1' / 'plans.json.gz').read_bytes()))
    if [p['name'] for p in plans] != list(pins['extractions']):
        raise ValueError('plan cohorts differ from the pinned extractions')
    cohorts = []
    census = None
    for cohort in plans:
        rows = [json.loads(line) for line in (V1.REPO / cohort['name']).read_text().splitlines() if line.strip()]
        new = L.labels(rows, chunks, inventory, most_specific=most_specific)
        census = census or new['statements']
        before = old.labels(rows, chunks, patterns)
        wider = V1.L.labels(rows, chunks)
        label = {p['name']: p['label'] for p in new['predicates']}
        grid = []
        for plan in cohort['plans']:
            independent = old.oracle(new['claims'], plan['threshold'])
            if sorted(sorted(c) for c in plan['components']) != independent['components']:
                raise ValueError(f"{cohort['name']} at {plan['threshold']}: production and oracle components differ")
            metric = old.score(new['pairs'], plan)
            unlabelled = sum(label.get(m['from']) is None for m in plan['moves'])
            is_covered = V1.L.covered(len(plan['moves']), unlabelled)
            grid.append({'threshold': plan['threshold'], 'merges': len(plan['merges']), 'moves': len(plan['moves']),
                         'movesOfUnlabelledPredicate': unlabelled, 'covered': is_covered,
                         **{k: metric[k] for k in ('mustMergePairs', 'mustNotMergePairs', 'trueFusions',
                                                   'forbiddenFusions', 'mustMergeRecall', 'forbiddenPairs',
                                                   'recoveredPairs')},
                         'screenPass': metric['pass'], 'pass': metric['pass'] and is_covered,
                         'verdict': 'pass' if metric['pass'] and is_covered else
                                    'insufficient coverage' if metric['pass'] else 'fail'})
        cohorts.append({'cohort': V1.cohort_name(cohort['name']), 'input': cohort['name'],
                        'eligible': {'812': before['coverage']['eligiblePredicates'],
                                     'v1': wider['coverage']['eligiblePredicates'],
                                     'v2': new['coverage']['eligiblePredicates']},
                        'coverage': new['coverage'], 'predicates': new['predicates'], 'thresholds': grid,
                        'passingThresholds': [r['threshold'] for r in grid if r['pass']]})
    return {'statements': census,
            'inventoryMap': L.inventory_map(chunks, patterns, inventory, most_specific), 'cohorts': cohorts}
