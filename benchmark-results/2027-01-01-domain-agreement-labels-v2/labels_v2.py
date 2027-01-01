"""Relation labels from MQuAKE's published templates for the domain-agreement screen (#53).

Method: PROTOCOL.md. Statement splitting and normalisation are the v1 record's (labels.statements,
labels.norm); eligibility and pairs are #812's rule.
"""
import importlib.util
import re
from collections import Counter, defaultdict
from itertools import combinations
from pathlib import Path

_V1 = Path(__file__).resolve().parent.parent / '2027-01-01-domain-agreement-labels' / 'labels.py'
_spec = importlib.util.spec_from_file_location('labels_v1', _V1)
v1 = importlib.util.module_from_spec(_spec)
_spec.loader.exec_module(v1)
norm = v1.norm

AMBIGUOUS = 'ambiguous'
INVERSE = '^-1'

# Amendment A2 (from review, post hoc): relations whose two directions are the same relation.
# Wikidata's spouse (P26) carries a symmetric constraint.
SYMMETRIC_RELATIONS = frozenset({'P26'})


def matchers(inventory):
    """(relation, compiled pattern) for every prompt: the prompt with {} as the subject, then the object."""
    out = []
    for relation, prompts in sorted(inventory.items()):
        for prompt in prompts:
            head, tail = prompt.split('{}', 1)
            pattern = re.compile('^' + re.escape(head) + '(.+?)' + re.escape(tail) + ' (.+)$')
            out.append((relation, pattern, len(head) + len(tail)))
    return out


def relation(statement, compiled, most_specific=False):
    """(relation, normalised subject, normalised object), AMBIGUOUS, or None when no prompt matches.

    Frozen rule: a statement matching more than one relation's prompt is AMBIGUOUS. Amendment A1
    (post hoc, most_specific=True): the match whose prompt has the most literal text wins; a tie is
    still AMBIGUOUS.
    """
    found = {}
    for rel, pattern, literal in compiled:
        match = pattern.match(statement)
        if match and match.group(1).strip() and match.group(2).strip():
            found.setdefault(rel, (literal, (rel, norm(match.group(1)), norm(match.group(2)))))
    if most_specific and len(found) > 1:
        longest = max(literal for literal, _ in found.values())
        found = {rel: hit for rel, hit in found.items() if hit[0] == longest}
    if len(found) > 1:
        return AMBIGUOUS
    return next(iter(found.values()), (None, None))[1]


def parse(chunk, compiled, census=None, most_specific=False):
    parsed = {}
    for number, text in v1.statements(chunk).items():
        found = relation(text, compiled, most_specific)
        if census is not None:
            census['unmatched' if found is None else 'ambiguous' if found == AMBIGUOUS else 'matched'] += 1
            if found not in (None, AMBIGUOUS):
                census['byRelation'][found[0]] += 1
        if found not in (None, AMBIGUOUS):
            parsed[number] = found
    return parsed


def support(fact, parsed):
    """Supporting statement number to label (relation, or relation^-1 when inverted)."""
    subject, obj = norm(fact['subject']), norm(fact['object'])
    out = {}
    for number, (rel, s, o) in parsed.items():
        if (subject, obj) == (s, o):
            out[number] = rel
        elif (subject, obj) == (o, s):
            out[number] = rel + INVERSE
    return out


def labels(rows, chunks, inventory, minimum=3, most_specific=False):
    compiled = matchers(inventory)
    census = {'matched': 0, 'unmatched': 0, 'ambiguous': 0, 'byRelation': Counter()}
    parsed_chunks = {}
    evidence = defaultdict(lambda: {'labels': set(), 'sources': set(), 'ambiguous': 0, 'unsupported': 0})
    claims, proofs = [], []
    for row in rows:
        chunk = row['chunk']
        if chunk not in parsed_chunks:
            parsed_chunks[chunk] = parse(chunks[chunk], compiled, census, most_specific)
        parsed = parsed_chunks[chunk]
        for index, fact in enumerate(row.get('extracted') or []):
            claim = dict(fact, id=f'{chunk}:{index}')
            claims.append(claim)
            supported = support(fact, parsed)
            found = set(supported.values())
            item = evidence[fact['predicate']]
            if len(found) == 1:
                item['labels'].update(found)
                item['sources'].update((chunk, n) for n in supported)
            elif found:
                item['ambiguous'] += 1
                item['labels'].update(found)
            else:
                item['unsupported'] += 1
            proofs.append({'id': claim['id'], 'labels': sorted([chunk, n, lab] for n, lab in supported.items())})
    predicates = []
    for name, item in sorted(evidence.items()):
        relations = {lab.removesuffix(INVERSE) for lab in item['labels']}
        mixed = any(r in item['labels'] and r + INVERSE in item['labels'] for r in relations)
        asymmetric = any(r in item['labels'] and r + INVERSE in item['labels'] and r not in SYMMETRIC_RELATIONS
                         for r in relations)
        eligible = len(item['labels']) == 1 and len(item['sources']) >= minimum and not item['ambiguous']
        predicates.append({'name': name, 'label': next(iter(item['labels'])) if eligible else None,
                           'observedLabels': sorted(item['labels']), 'orientationMixed': mixed,
                           'asymmetricMixed': asymmetric,
                           'sourceStatements': len(item['sources']), 'ambiguousFacts': item['ambiguous'],
                           'unsupportedFacts': item['unsupported']})
    eligible = [p for p in predicates if p['label'] is not None]
    pairs = [{'left': a['name'], 'right': b['name'], 'mustMerge': a['label'] == b['label'],
              'leftRelation': a['label'], 'rightRelation': b['label']} for a, b in combinations(eligible, 2)]
    census['byRelation'] = dict(sorted(census['byRelation'].items()))
    return {'claims': claims, 'proofs': proofs, 'predicates': predicates, 'pairs': pairs, 'statements': census,
            'coverage': {'facts': len(claims), 'predicates': len(predicates), 'eligiblePredicates': len(eligible),
                         'supportedFacts': sum(1 for p in proofs if p['labels']),
                         'orientationMixedPredicates': sum(p['orientationMixed'] for p in predicates),
                         'asymmetricMixedPredicates': sum(p['asymmetricMixed'] for p in predicates),
                         'ambiguousFacts': sum(p['ambiguousFacts'] for p in predicates),
                         'unsupportedFacts': sum(p['unsupportedFacts'] for p in predicates)}}


def inventory_map(chunks, patterns, inventory, most_specific=False):
    """Each #812 inventory relation mapped to the MQuAKE relation ids its matched statements get."""
    compiled = matchers(inventory)
    seen = defaultdict(set)
    for chunk in chunks:
        for text in v1.statements(chunk).values():
            for pattern, _si, rel812, _oi in patterns:
                if re.match(pattern, text):
                    found = relation(text, compiled, most_specific)
                    seen[rel812].add(found[0] if isinstance(found, tuple) else str(found))
                    break
    return {rel: sorted(ids) for rel, ids in sorted(seen.items())}
