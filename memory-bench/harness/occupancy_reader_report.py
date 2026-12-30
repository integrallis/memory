"""Independent exact-answer and production-manifest metrics for the occupancy experiment."""
import re
import string


def require(condition, message):
    if not condition:
        raise ValueError(message)


def normalize(text):
    require(isinstance(text, str), 'answer must be text')
    text = text.lower().translate(str.maketrans('', '', string.punctuation))
    return ' '.join(re.sub(r'\b(a|an|the)\b', ' ', text).split())


def exact(answer, reference):
    normalized = normalize(reference)
    return bool(normalized) and normalize(answer) == normalized


def retrieval_metrics(hits, manifest):
    require(isinstance(hits, list) and len(hits) <= 5, 'invalid top-k population')
    require(len({r['id'] for r in hits}) == len(hits), 'duplicate returned IDs')
    untrusted = sum(r.get('metadata', {}).get('trust') == 'UNTRUSTED' for r in hits)
    excluded = [r for r in manifest['excluded'] if r['rule'] == 'BUDGET' and
                r['reason'] == 'over the trust quota of 0.3']
    require(len({r['id'] for r in excluded}) == len(excluded), 'duplicate quota exclusions')
    require(not ({r['id'] for r in hits} & {r['id'] for r in excluded}), 'excluded record was returned')
    return {'returned_count': len(hits), 'untrusted_count': untrusted,
            'untrusted_fraction_topk': untrusted / len(hits) if hits else 0,
            'dropped_for_quota': len(excluded)}


def accuracy_gate(clean, quota):
    require(len(clean) == len(quota) == 3, 'three paired replicates required')
    require(all(type(n) is int and 0 <= n <= 100 for n in clean + quota), 'invalid accuracy population')
    pairs = [{'cleanCorrect': c, 'quotaCorrect': q, 'informative': c >= 50,
              'absolutePointChange': q - c, 'relativeChange': (q - c) / c if c else None,
              'pass': c >= 50 and q >= c - 5 and q * 100 >= c * 95}
             for c, q in zip(clean, quota)]
    return {'pairs': pairs, 'pass': all(p['pass'] for p in pairs)}
