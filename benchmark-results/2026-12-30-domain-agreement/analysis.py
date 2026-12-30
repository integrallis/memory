"""Template-grounded labels and an independent object-domain oracle. No inference."""
import ast
from collections import defaultdict
from itertools import combinations
import re


def require(value, reason):
    if not value:
        raise ValueError(reason)


def norm(value):
    return ' '.join(re.sub(r'[\W_]+', ' ', value.lower()).split())


def patterns_from(path):
    tree = ast.parse(path.read_text())
    for node in tree.body:
        if isinstance(node, ast.Assign) and any(isinstance(t, ast.Name) and t.id == 'PATTERNS' for t in node.targets):
            return ast.literal_eval(node.value)
    raise ValueError('source template inventory missing')


def native_statements(text, patterns):
    result = []
    for position, sentence in re.findall(r'(\d+)\.\s+([^.]*?\.)', text):
        for pattern, si, relation, oi in patterns:
            match = re.match(pattern, sentence.strip().rstrip('.'))
            if match:
                result.append((int(position), norm(match.group(si)), relation, norm(match.group(oi))))
                break
    return result


def labels(rows, chunks, patterns, minimum=3):
    evidence = defaultdict(lambda: {'labels': set(), 'sources': set(), 'ambiguous': 0, 'unsupported': 0})
    claims, proofs = [], []
    seen_chunks = set()
    for row in rows:
        chunk = row['chunk']
        require(type(chunk) is int and 0 <= chunk < len(chunks) and chunk not in seen_chunks,
                'missing or duplicate source chunk')
        seen_chunks.add(chunk)
        native = native_statements(chunks[chunk], patterns)
        for index, fact in enumerate(row['extracted']):
            require(all(isinstance(fact.get(k), str) and fact[k].strip() for k in ('subject', 'predicate', 'object')),
                    'blank or malformed extracted claim')
            require(type(fact.get('singleValued')) is bool, 'missing cardinality')
            claim = dict(fact, id=f'{chunk}:{index}')
            claims.append(claim)
            matches = [r for r in native if r[1] == norm(fact['subject']) and r[3] == norm(fact['object'])]
            relations = {r[2] for r in matches}
            item = evidence[fact['predicate']]
            if len(relations) == 1:
                item['labels'].update(relations)
                item['sources'].update(matches)
            elif relations:
                item['ambiguous'] += 1
            else:
                item['unsupported'] += 1
            proofs.append({'id': claim['id'], 'sourceStatements': [list(r) for r in matches]})
    predicates = []
    for name, item in sorted(evidence.items()):
        eligible = len(item['labels']) == 1 and len(item['sources']) >= minimum and not item['ambiguous']
        predicates.append({'name': name, 'label': next(iter(item['labels'])) if eligible else None,
                           'observedRelations': sorted(item['labels']), 'sourceStatements': len(item['sources']),
                           'ambiguousFacts': item['ambiguous'], 'unsupportedFacts': item['unsupported']})
    eligible = [row for row in predicates if row['label'] is not None]
    pairs = [{'left': a['name'], 'right': b['name'], 'mustMerge': a['label'] == b['label'],
              'leftRelation': a['label'], 'rightRelation': b['label']} for a, b in combinations(eligible, 2)]
    return {'claims': claims, 'proofs': proofs, 'predicates': predicates, 'pairs': pairs,
            'coverage': {'facts': len(claims), 'predicates': len(predicates), 'eligiblePredicates': len(eligible),
                         'ambiguousFacts': sum(p['ambiguousFacts'] for p in predicates),
                         'unsupportedFacts': sum(p['unsupportedFacts'] for p in predicates)}}


def oracle(facts, threshold):
    require(0 <= threshold <= 1, 'threshold outside [0,1]')
    domains = defaultdict(set)
    for fact in facts:
        domains[fact['predicate']].add(fact['object'].strip().lower())
    names = sorted(domains)
    edges = []
    parent = {p: p for p in names}
    def root(p):
        while parent[p] != p:
            parent[p] = parent[parent[p]]
            p = parent[p]
        return p
    overlaps = []
    for a, b in combinations(names, 2):
        intersection = len(domains[a] & domains[b]); union = len(domains[a] | domains[b])
        overlaps.append({'left': a, 'right': b, 'intersection': intersection, 'union': union})
        if intersection / union >= threshold:
            edges.append([a, b]); parent[root(b)] = root(a)
    groups = defaultdict(list)
    for name in names:
        groups[root(name)].append(name)
    return {'domains': {name: sorted(domains[name]) for name in names}, 'edges': edges,
            'components': sorted(sorted(group) for group in groups.values() if len(group) > 1),
            'overlaps': overlaps}


def score(pairs, plan):
    component = {name: i for i, group in enumerate(plan['components']) for name in group}
    positives = sum(pair['mustMerge'] for pair in pairs)
    negatives = len(pairs) - positives
    true, forbidden = [], []
    for pair in pairs:
        if pair['left'] in component and component.get(pair['right']) == component[pair['left']]:
            (true if pair['mustMerge'] else forbidden).append([pair['left'], pair['right']])
    recall = len(true) / positives if positives else None
    return {'mustMergePairs': positives, 'mustNotMergePairs': negatives, 'trueFusions': len(true),
            'forbiddenFusions': len(forbidden), 'mustMergeRecall': recall,
            'forbiddenPairs': forbidden, 'recoveredPairs': true,
            'pass': bool(positives and negatives and not forbidden and recall >= .5)}
