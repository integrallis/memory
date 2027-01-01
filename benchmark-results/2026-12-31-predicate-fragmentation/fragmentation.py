"""Predicate fragmentation inside and outside the fed-back top 80 (#52). Method: PROTOCOL.md.

Reads only committed claim sets pinned in inputs.json. No inference, network or external data.
"""
import hashlib
import json
from pathlib import Path

# MemoryApiController.KNOWN_PREDICATES (memory-server, MemoryApiController.java:107).
FED_BACK = 80
AUXILIARIES = {'is', 'was', 'were', 'are', 'be', 'been', 'being', 'has', 'had', 'have'}
PREPOSITIONS = {'of', 'to', 'by', 'in', 'at', 'with', 'for', 'on', 'from', 'as', 'into'}
TAIL_SHARE_FLOOR = 0.05


def stem(predicate):
    tokens = [t for t in predicate.lower().replace('_', '-').split('-') if t]
    start, end = 0, len(tokens)
    while start < end and tokens[start] in AUXILIARIES:
        start += 1
    while end > start and tokens[end - 1] in PREPOSITIONS:
        end -= 1
    kept = tokens[start:end]
    return '-'.join(kept) if kept else predicate


def production_order(counts):
    """MemoryStore.knownPredicates: claim count descending, then name ascending."""
    return sorted(counts, key=lambda p: (-counts[p], p))


def side(predicates, counts, total):
    claims = sum(counts[p] for p in predicates)
    stems = {stem(p) for p in predicates}
    return {
        'predicates': len(predicates),
        'claims': claims,
        'claimShare': claims / total if total else 0.0,
        'stems': len(stems),
        'fragmentationRate': len(predicates) / len(stems) if stems else None,
    }


def measure(counts):
    ordered = production_order(counts)
    head, tail = ordered[:FED_BACK], ordered[FED_BACK:]
    total = sum(counts.values())
    head_stems = {stem(p) for p in head}
    return {
        'claims': total,
        'predicates': len(ordered),
        'head': side(head, counts, total),
        'tail': side(tail, counts, total),
        'headPredicates': head,
        'tailPredicates': [{'predicate': p, 'claims': counts[p], 'stem': stem(p)} for p in tail],
        'tailWithHeadStem': [
            {'predicate': p, 'claims': counts[p], 'stem': stem(p)}
            for p in tail if stem(p) in head_stems
        ],
    }


def widen(m):
    tail, head = m['tail'], m['head']
    return (tail['claimShare'] >= TAIL_SHARE_FLOOR
            and tail['fragmentationRate'] is not None
            and head['fragmentationRate'] is not None
            and tail['fragmentationRate'] > head['fragmentationRate'])


def verified(path, sha256):
    actual = hashlib.sha256(Path(path).read_bytes()).hexdigest()
    if actual != sha256:
        raise ValueError(f'{path}: sha256 {actual}, inputs.json pins {sha256}')
    return Path(path)


# The frozen protocol's reading: ADMITTED rows only. Its premise, that other outcomes are decisions
# about claims already counted, is false: these outcomes also store the candidate under its own id
# (AdmissionJournal.Outcome; PROTOCOL.md amendment A1), and none of their ids is also ADMITTED.
FROZEN_OUTCOMES = ('ADMITTED',)
STORED_OUTCOMES = ('ADMITTED', 'NEAR_DUPLICATE', 'SUPERSEDED', 'SUPERSESSION_REFUSED', 'POSSIBLE_UPDATE')


def journal_counts(path, outcomes=FROZEN_OUTCOMES):
    seen, counts = set(), {}
    for line in Path(path).read_text().splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        predicate = (row.get('predicate') or '').strip()
        if row.get('outcome') not in outcomes or not predicate or row['recordId'] in seen:
            continue
        seen.add(row['recordId'])
        counts[predicate] = counts.get(predicate, 0) + 1
    return counts


def extraction_counts(path):
    counts = {}
    for line in Path(path).read_text().splitlines():
        if not line.strip():
            continue
        for fact in json.loads(line).get('extracted') or []:
            predicate = (fact.get('predicate') or '').strip()
            if predicate:
                counts[predicate] = counts.get(predicate, 0) + 1
    return counts


def cohort_name(relative):
    if relative.endswith('a11_journal_recovered.jsonl'):
        return 'a11-mh_6k'
    # modeljars_org.modeljars.huggingface_<owner>.<model>-gguf.<quant>_<version>.jsonl
    marker = Path(relative).name.removeprefix('modeljars_org.modeljars.huggingface_')
    return 's1-' + marker.split('.', 1)[1].split('-gguf', 1)[0]


def cohort(relative, counts, reading):
    m = measure(counts)
    m['widen'] = widen(m)
    return {'cohort': cohort_name(relative), 'input': relative, 'reading': reading, **m}


def decide(cohorts):
    return 'widen' if any(c['widen'] for c in cohorts) else 'do not widen on this evidence'


def run(repository, pinned=None):
    if pinned is None:
        pinned = json.loads((Path(__file__).resolve().parent / 'inputs.json').read_text())['artifacts']
    frozen, amended = [], []
    for relative, sha in pinned.items():
        path = verified(Path(repository) / relative, sha)
        if 'a11_journal' in relative:
            frozen.append(cohort(relative, journal_counts(path, FROZEN_OUTCOMES), 'frozen'))
            amended.append(cohort(relative, journal_counts(path, STORED_OUTCOMES), 'A1'))
        else:
            row = cohort(relative, extraction_counts(path), 'frozen')
            frozen.append(row)
            amended.append(row)
    return {
        'method': 'PROTOCOL.md (frozen) and its amendment A1',
        'fedBack': FED_BACK,
        'tailShareFloor': TAIL_SHARE_FLOOR,
        'cohorts': frozen + [c for c in amended if c['reading'] == 'A1'],
        'decision': decide(frozen),
        'decisionA1': decide(amended),
    }
