"""List the predicate consolidation dry-run plans #812 retained (#54). Method: PROTOCOL.md.

Reads committed files only. No inference, network, Java or external data; applies nothing.
"""
import gzip
import hashlib
import json
from pathlib import Path


def cohort_name(name):
    # .../modeljars_org.modeljars.huggingface_<owner>.<model>-gguf.<quant>_<version>.jsonl
    marker = Path(name).name.removeprefix('modeljars_org.modeljars.huggingface_')
    return marker.split('.', 1)[1].split('-gguf', 1)[0]


def describe(merge, label):
    members = ', '.join(
        f"{m['predicate']} [{label.get(m['predicate']) or 'unlabelled'}] ({m['claims']} claims, {m['subjects']} subjects)"
        for m in merge['members'])
    return (f"{merge['target']} <- {members}; {merge['sharedSubjects']} shared subjects; "
            f"keys {merge['keysBefore']} -> {merge['keysAfter']}")


def rows(record):
    """record: the domain-agreement record directory (published-1/ and summary.json inside)."""
    record = Path(record)
    attempt = record / 'published-1'
    manifest = json.loads((attempt / 'manifest.json').read_text())

    def pinned(name):
        raw = (attempt / name).read_bytes()
        if hashlib.sha256(raw).hexdigest() != manifest[name]:
            raise ValueError(name + ' differs from its manifest')
        return json.loads(gzip.decompress(raw))

    cohorts = pinned('plans.json.gz')
    labels = {c['name']: {p['name']: p['label'] for p in c['predicates']} for c in pinned('labels.json.gz')}
    screen = {m['name']: {t['threshold']: t for t in m['thresholds']}
              for m in json.loads((record / 'summary.json').read_text())['models']}
    out = []
    for cohort in cohorts:
        for plan in cohort['plans']:
            row = screen.get(cohort['name'], {}).get(plan['threshold'])
            if row is None:
                raise ValueError(f"no screen row for {cohort['name']} at {plan['threshold']}")
            totals = plan['totals']
            label = labels[cohort['name']]
            unscreened = [m for m in plan['merges'] if any(label.get(x['predicate']) is None for x in m['members'])]
            out.append({
                'cohort': cohort_name(cohort['name']),
                'threshold': plan['threshold'],
                'planId': plan['planId'],
                'merges': len(plan['merges']),
                'moves': len(plan['moves']),
                'newlyFiring': len(plan['newlyFiring']),
                'stoppedFiring': len(plan['stoppedFiring']),
                'claims': totals['claims'],
                'predicatesBefore': totals['predicatesBefore'],
                'predicatesAfter': totals['predicatesAfter'],
                'keysBefore': totals['keysBefore'],
                'keysAfter': totals['keysAfter'],
                'forbiddenFusions': row['forbiddenFusions'],
                'mustMergeRecall': row['mustMergeRecall'],
                'mustMergePairs': row['mustMergePairs'],
                'mustNotMergePairs': row['mustNotMergePairs'],
                'mergesWithUnlabelledMember': len(unscreened),
                'movesOfUnlabelledPredicate': sum(label.get(mv['from']) is None for mv in plan['moves']),
                'mergeList': [describe(m, label) for m in plan['merges']],
            })
    return out
