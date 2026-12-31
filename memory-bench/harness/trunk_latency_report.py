"""Independent interval checks and nearest-rank summaries for trunk contention receipts."""
import math
import re
import statistics


def require(condition, message):
    if not condition:
        raise ValueError(message)


def distribution(values):
    ordered = sorted(values)
    if not ordered:
        return {'count': 0, 'p50Ns': None, 'p99Ns': None}
    return {'count': len(ordered),
            'p50Ns': ordered[math.ceil(len(ordered) * .50) - 1],
            'p99Ns': ordered[math.ceil(len(ordered) * .99) - 1]}


def overlaps(a, b):
    return a['startNs'] < b['endNs'] and b['startNs'] < a['endNs']


def interval(row):
    start, end = row.get('startNs'), row.get('endNs')
    require(type(start) is int and type(end) is int and 0 <= start < end, 'invalid interval')
    require(row.get('status') == 200, 'unexpected HTTP status')
    require(isinstance(row.get('responseSha256'), str) and
            re.fullmatch('[0-9a-f]{64}', row['responseSha256']), 'missing response digest')


def summarize(trace, writes, rebuilds, *, contended, minimum_overlap=100):
    require(len(trace) == len(writes), 'missing or extra commands')
    require(len({r['id'] for r in trace}) == len(trace), 'duplicate trace IDs')
    stored, replacements = set(), set()
    previous_end = -1
    for expected, row in zip(trace, writes):
        require(all(row.get(k) == expected[k] for k in ['id', 'ordinal', 'phase', 'method']),
                'changed or reordered trace')
        interval(row)
        require(row['startNs'] >= previous_end, 'sequential writer intervals overlap')
        previous_end = row['endNs']
        identifier = row.get('storedId')
        require(isinstance(identifier, str) and identifier and identifier not in stored,
                'missing or duplicate stored ID')
        stored.add(identifier)
        if row['method'] == 'PUT':
            replacement = row.get('returnedId')
            require(isinstance(replacement, str) and replacement and replacement != identifier
                    and replacement not in replacements, 'missing or duplicate replacement')
            replacements.add(replacement)
        else:
            require(row['method'] == 'DELETE' and row.get('returnedId') is None,
                    'invalid deletion receipt')
    require(not (stored & replacements), 'replacement aliases a seeded record')
    previous_end = -1
    for row in rebuilds:
        interval(row)
        require(row['startNs'] >= previous_end, 'sequential rebuild intervals overlap')
        previous_end = row['endNs']
        require(isinstance(row.get('ids'), list) and row['ids'] and
                len(set(row['ids'])) == len(row['ids']), 'empty or duplicate rebuild IDs')
    require(contended or not rebuilds, 'baseline contains concurrent rebuilds')
    result = {}
    for method in ['PUT', 'DELETE']:
        measured = [r for r in writes if r['phase'] == 'measured' and r['method'] == method]
        require(measured, 'missing measured method')
        overlapping = [r for r in measured if any(overlaps(r, b) for b in rebuilds)]
        require(not contended or len(overlapping) >= minimum_overlap, 'insufficient observed contention')
        result[method] = {name: distribution([r['endNs'] - r['startNs'] for r in rows])
                          for name, rows in [('all', measured), ('overlap', overlapping)]}
    result['rebuild'] = distribution([r['endNs'] - r['startNs'] for r in rebuilds])
    return result


def material_signal(baseline, contended):
    require(len(baseline) == len(contended) == 3, 'three paired forks are required')
    result = {}
    for method in ['PUT', 'DELETE']:
        ratios = [b[method]['all']['p99Ns'] / a[method]['all']['p99Ns']
                  for a, b in zip(baseline, contended)]
        result[method] = {'pairedP99Ratios': ratios, 'medianRatio': statistics.median(ratios),
                          'material': min(ratios) > 1 and statistics.median(ratios) >= 1.20}
    return result
