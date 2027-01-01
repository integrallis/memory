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


def journal_counts(path):
    seen, counts = set(), {}
    for line in Path(path).read_text().splitlines():
        if not line.strip():
            continue
        row = json.loads(line)
        predicate = (row.get('predicate') or '').strip()
        if row.get('outcome') != 'ADMITTED' or not predicate or row['recordId'] in seen:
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


def run(repository):
    pinned = json.loads((Path(__file__).resolve().parent / 'inputs.json').read_text())['artifacts']
    cohorts = []
    for relative, sha in pinned.items():
        path = verified(Path(repository) / relative, sha)
        counts = journal_counts(path) if 'a11_journal' in relative else extraction_counts(path)
        m = measure(counts)
        m['widen'] = widen(m)
        cohorts.append({'cohort': cohort_name(relative), 'input': relative, **m})
    return {
        'method': 'PROTOCOL.md',
        'fedBack': FED_BACK,
        'tailShareFloor': TAIL_SHARE_FLOOR,
        'cohorts': cohorts,
        'decision': 'widen' if any(c['widen'] for c in cohorts) else 'do not widen on this evidence',
    }
