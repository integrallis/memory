"""Wider source-grounded relation labels for the domain-agreement screen (#53). Method: PROTOCOL.md.

No inference. Normalisation is #812's (analysis.norm); eligibility and pairs follow #812's rule.
"""
import re
from collections import defaultdict
from itertools import combinations

LINE = re.compile(r'^(\d+)\. (.+)$')
COVERAGE_FLOOR = 0.8


def norm(value):
    return ' '.join(re.sub(r'[\W_]+', ' ', value.lower()).split())


def statements(chunk):
    """Numbered statements of a chunk, by number; the last line only if a newline follows it."""
    lines = chunk.split('\n')
    if not chunk.endswith('\n'):
        lines = lines[:-1]
    found, conflicted = {}, set()
    for line in lines:
        match = LINE.match(line)
        if not match:
            continue
        number, text = int(match.group(1)), match.group(2)
        text = text[:-1] if text.endswith('.') else text
        if number in found and found[number] != text:
            conflicted.add(number)
        found.setdefault(number, text)
    return {n: t for n, t in found.items() if n not in conflicted}


def spans(tokens, needle):
    """Start indices where the token list `needle` occurs in `tokens`."""
    n = len(needle)
    return [i for i in range(len(tokens) - n + 1) if n and tokens[i:i + n] == needle]


def template(statement, subject, obj):
    """The statement with the subject and object spans masked, or None unless each occurs once."""
    tokens, s, o = norm(statement).split(), norm(subject).split(), norm(obj).split()
    at_s, at_o = spans(tokens, s), spans(tokens, o)
    if len(at_s) != 1 or len(at_o) != 1:
        return None
    (i,), (j,) = at_s, at_o
    if i < j + len(o) and j < i + len(s):
        return None  # overlapping spans
    out, k = [], 0
    while k < len(tokens):
        if k == i:
            out.append('{S}'); k += len(s)
        elif k == j:
            out.append('{O}'); k += len(o)
        else:
            out.append(tokens[k]); k += 1
    return ' '.join(out)


def support(fact, statements_by_number):
    """Supporting statement number to masked template, for one extracted fact."""
    out = {}
    for number, text in statements_by_number.items():
        masked = template(text, fact['subject'], fact['object'])
        if masked is not None:
            out[number] = masked
    return out


def labels(rows, chunks, minimum=3):
    evidence = defaultdict(lambda: {'labels': set(), 'sources': set(), 'ambiguous': 0, 'unsupported': 0})
    claims, proofs = [], []
    for row in rows:
        chunk = row['chunk']
        found = statements(chunks[chunk])
        for index, fact in enumerate(row.get('extracted') or []):
            claim = dict(fact, id=f'{chunk}:{index}')
            claims.append(claim)
            supported = support(fact, found)
            relations = set(supported.values())
            item = evidence[fact['predicate']]
            if len(relations) == 1:
                item['labels'].update(relations)
                item['sources'].update((chunk, n) for n in supported)
            elif relations:
                item['ambiguous'] += 1
            else:
                item['unsupported'] += 1
            proofs.append({'id': claim['id'], 'statements': sorted([chunk, n, t] for n, t in supported.items())})
    predicates = []
    for name, item in sorted(evidence.items()):
        eligible = len(item['labels']) == 1 and len(item['sources']) >= minimum and not item['ambiguous']
        predicates.append({'name': name, 'label': next(iter(item['labels'])) if eligible else None,
                           'observedRelations': sorted(item['labels']), 'sourceStatements': len(item['sources']),
                           'ambiguousFacts': item['ambiguous'], 'unsupportedFacts': item['unsupported']})
    eligible = [p for p in predicates if p['label'] is not None]
    pairs = [{'left': a['name'], 'right': b['name'], 'mustMerge': a['label'] == b['label'],
              'leftRelation': a['label'], 'rightRelation': b['label']} for a, b in combinations(eligible, 2)]
    return {'claims': claims, 'proofs': proofs, 'predicates': predicates, 'pairs': pairs,
            'coverage': {'facts': len(claims), 'predicates': len(predicates), 'eligiblePredicates': len(eligible),
                         'supportedFacts': sum(1 for p in proofs if p['statements']),
                         'ambiguousFacts': sum(p['ambiguousFacts'] for p in predicates),
                         'unsupportedFacts': sum(p['unsupportedFacts'] for p in predicates)}}


def inventory_templates(chunks, patterns):
    """For each #812 inventory relation, the masked templates its matched statements produce."""
    seen = defaultdict(set)
    for chunk in chunks:
        for text in statements(chunk).values():
            for pattern, si, relation, oi in patterns:
                match = re.match(pattern, text)
                if match:
                    masked = template(text, match.group(si), match.group(oi))
                    if masked is not None:
                        seen[relation].add(masked)
                    break
    return {relation: sorted(found) for relation, found in sorted(seen.items())}


def swap(masked):
    """The same template with subject and object exchanged: the other orientation."""
    return masked.replace('{S}', '\0').replace('{O}', '{S}').replace('\0', '{O}')


def orientation_mixed(templates):
    """Whether a predicate's observed templates include one template in both orientations."""
    seen = set(templates)
    return any(swap(t) in seen for t in seen if swap(t) != t)


# A1 correction (from review): relations whose two directions are the same relation. Wikidata's
# spouse (P26) carries a symmetric constraint; FactConsolidation states it "{S} is married to {O}".
SYMMETRIC_TEMPLATES = frozenset({'{S} is married to {O}'})


def asymmetric_mixed(templates):
    """Orientation-mixed through at least one relation whose direction matters."""
    seen = set(templates)
    return any(swap(t) in seen and swap(t) != t and t not in SYMMETRIC_TEMPLATES
               and swap(t) not in SYMMETRIC_TEMPLATES for t in seen)


def covered(moves, unlabelled):
    """The protocol's coverage condition: at least 80% of moving claims carry a labelled predicate."""
    return moves > 0 and (moves - unlabelled) / moves >= COVERAGE_FLOOR
