"""Re-score #812's retained domain-agreement plans under the wider labels (#53). PROTOCOL.md."""
import gzip
import hashlib
import importlib.util
import json
from pathlib import Path

import labels as L

RECORD = Path(__file__).resolve().parent
RESULTS = RECORD.parent
REPO = RESULTS.parent
SOURCE = RESULTS / '2026-12-30-domain-agreement'


def sha(path):
    return hashlib.sha256(Path(path).read_bytes()).hexdigest()


def pinned():
    pins = json.loads((RECORD / 'inputs.json').read_text())
    for relative, digest in pins['record'].items():
        if sha(RESULTS / relative) != digest:
            raise ValueError('pinned #812 file changed: ' + relative)
    for relative, digest in pins['extractions'].items():
        if sha(REPO / relative) != digest:
            raise ValueError('pinned extraction changed: ' + relative)
    return pins


def analysis():
    spec = importlib.util.spec_from_file_location('analysis812', SOURCE / 'analysis.py')
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def cohort_name(name):
    marker = Path(name).name.removeprefix('modeljars_org.modeljars.huggingface_')
    return marker.split('.', 1)[1].split('-gguf', 1)[0]


def report():
    pins = pinned()
    old = analysis()
    with gzip.open(SOURCE / 'published-1' / 'source-chunks.json.gz', 'rb') as f:
        raw = f.read()
    if hashlib.sha256(raw).hexdigest() != pins['chunkSha256']:
        raise ValueError('source corpus differs')
    chunks = [text for c in json.loads(raw)['contexts'] for text in c['chunks']]
    patterns = old.patterns_from(SOURCE / 'source-ground-truth.py')
    consistency = L.inventory_templates(chunks, patterns)
    plans = json.loads(gzip.decompress((SOURCE / 'published-1' / 'plans.json.gz').read_bytes()))
    if [p['name'] for p in plans] != list(pins['extractions']):
        raise ValueError('plan cohorts differ from the pinned extractions')
    cohorts = []
    for cohort in plans:
        rows = [json.loads(line) for line in (REPO / cohort['name']).read_text().splitlines() if line.strip()]
        new = L.labels(rows, chunks)
        before = old.labels(rows, chunks, patterns)
        label = {p['name']: p['label'] for p in new['predicates']}
        grid = []
        for plan in cohort['plans']:
            independent = old.oracle(new['claims'], plan['threshold'])
            if sorted(sorted(c) for c in plan['components']) != independent['components']:
                raise ValueError(f"{cohort['name']} at {plan['threshold']}: production and oracle components differ")
            metric = old.score(new['pairs'], plan)
            unlabelled_moves = sum(label.get(m['from']) is None for m in plan['moves'])
            unlabelled_merges = sum(any(label.get(x['predicate']) is None for x in m['members']) for m in plan['merges'])
            is_covered = L.covered(len(plan['moves']), unlabelled_moves)
            grid.append({
                'threshold': plan['threshold'], 'merges': len(plan['merges']), 'moves': len(plan['moves']),
                'mergesWithUnlabelledMember': unlabelled_merges, 'movesOfUnlabelledPredicate': unlabelled_moves,
                'covered': is_covered, **{k: metric[k] for k in
                    ('mustMergePairs', 'mustNotMergePairs', 'trueFusions', 'forbiddenFusions',
                     'mustMergeRecall', 'forbiddenPairs', 'recoveredPairs')},
                'screenPass': metric['pass'], 'pass': metric['pass'] and is_covered,
                'verdict': ('pass' if metric['pass'] and is_covered else
                            'insufficient coverage' if metric['pass'] else 'fail')})
        wider = {p['name']: p for p in new['predicates']}
        a1 = []
        for p in before['predicates']:
            if p['label'] is None:
                continue
            seen = set(wider[p['name']]['observedRelations'])
            a1.append({'predicate': p['name'], 'label812': p['label'], 'widerTemplates': len(seen),
                       'orientationMixed': L.orientation_mixed(seen),
                       'asymmetricMixed': L.asymmetric_mixed(seen), 'ambiguousFacts': wider[p['name']]['ambiguousFacts']})
        cohorts.append({
            'cohort': cohort_name(cohort['name']), 'input': cohort['name'],
            'amendmentA1': a1,
            'coverageBefore': before['coverage'], 'coverageAfter': new['coverage'],
            'predicates': new['predicates'], 'thresholds': grid,
            'passingThresholds': [r['threshold'] for r in grid if r['pass']]})
    return {'method': 'PROTOCOL.md', 'inventoryTemplates': consistency,
            'inventorySplits': {k: v for k, v in consistency.items() if len(v) > 1},
            'cohorts': cohorts}
