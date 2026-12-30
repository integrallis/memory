#!/usr/bin/env python3
"""Validate paired published-task observations and apply the frozen X1 rule."""
import argparse
from collections import defaultdict
import hashlib
import json
import math
from pathlib import Path
import random
import statistics

HERE = Path(__file__).resolve().parent


def require(condition, message):
    if not condition:
        raise ValueError(message)


def file_precision(file_lists, gold):
    union = set().union(*map(set, file_lists))
    return len(union & set(gold)) / len(union) if union else 0


def bootstrap(groups):
    rng = random.Random(295)
    names = sorted(groups)
    values = []
    for _ in range(10000):
        sample = []
        for name in rng.choices(names, k=len(names)):
            sample.extend(rng.choices(groups[name], k=len(groups[name])))
        values.append(statistics.mean(sample))
    values.sort()

    def percentile(p):
        position = p * (len(values) - 1)
        lower = math.floor(position)
        return values[lower] + (values[math.ceil(position)] - values[lower]) * (position - lower)

    return percentile(.025), percentile(.975)


def decision(datasets):
    require(set(datasets) == {'python', 'java'}, 'both datasets required')
    if any(d['queries'] < 10 or d['repositories'] < 2 for d in datasets.values()):
        return 'NO DATA'
    if all(d['ci95'][0] > 0 and d['unresolved_occupancy'] >= .20 for d in datasets.values()):
        return 'PASS'
    return 'KILL'


def validate(rows):
    require(len(rows) > 2 and rows[0].get('kind') == 'start' and rows[-1].get('kind') == 'complete',
            'missing start/completion evidence')
    require(sum(r.get('kind') == 'start' for r in rows) == 1
            and sum(r.get('kind') == 'complete' for r in rows) == 1, 'duplicate boundaries')
    require(all(r.get('kind') in {'start', 'cache', 'task', 'observation', 'complete'} for r in rows),
            'unknown observation kind')
    caches = [r for r in rows if r['kind'] == 'cache']
    require(len(caches) == 1 and caches[0]['sha256'] == rows[-1]['cacheSha256'], 'cache hash mismatch')
    tasks = {}
    counts = defaultdict(int)
    for row in rows:
        if row['kind'] != 'task':
            continue
        key = row['population'], row['id']
        require(key not in tasks, 'duplicate task')
        require(type(row['resolved']) is bool and row['gold'], 'unknown label/gold')
        require(0 < row['memoryTokens'] <= 512 and 0 < row['queryTokens'] <= 512, 'unbounded input')
        require(len(row['files']) == len(set(row['files'])), 'duplicate rendered file')
        tasks[key] = row
        counts[row['population']] += 1
    require(dict(counts) == {'python': 273, 'java': 43}, 'incomplete population')
    for (population, identity), task in tasks.items():
        earlier = sorted((t for (p, _), t in tasks.items() if p == population and t['repo'] == task['repo']
                          and t['position'] < task['position']), key=lambda t: t['position'])
        require(task['previous'] == [t['id'] for t in earlier], 'future/foreign/omitted previous task')
        require(task['eligible'] == (len(earlier) >= 5), 'changed warm-up population')
    observations = {}
    for row in rows:
        if row['kind'] != 'observation':
            continue
        key = row['population'], row['query'], row['seed'], row['arm']
        require(key not in observations and row['seed'] in (1, 2, 3) and row['arm'] in {'A', 'S', 'F', 'L'},
                'duplicate or unknown arm/seed')
        task = tasks.get((row['population'], row['query']))
        require(task and task['eligible'] and row['repo'] == task['repo'], 'unqualified query')
        ids = row['ids']
        require(len(ids) == len(set(ids)) and len(ids) <= 5 and set(ids) <= set(task['previous']),
                'unbounded or leaked retrieval')
        selected = [tasks[row['population'], identity] for identity in ids]
        union = set().union(*(set(t['files']) for t in selected))
        require(set(row['files']) == union, 'scored an unrendered file')
        expected = file_precision([t['files'] for t in selected], task['gold'])
        require(math.isclose(row['precision'], expected, abs_tol=1e-12), 'precision mismatch')
        require(math.isclose(row['fileRecall'], len(union & set(task['gold'])) / len(set(task['gold'])),
                             abs_tol=1e-12), 'recall mismatch')
        require(row['hit'] == bool(union & set(task['gold'])), 'hit mismatch')
        require(row['returnedSlots'] == len(ids) and row['unresolvedSlots'] == sum(not t['resolved'] for t in selected),
                'slot accounting mismatch')
        require(row['tokens'] == sum(t['memoryTokens'] for t in selected) and row['tokens'] <= 2560,
                'recall budget mismatch')
        resolved_count = sum(tasks[row['population'], i]['resolved'] for i in task['previous'])
        if row['arm'] in ('S', 'F'):
            require(all(t['resolved'] for t in selected) and len(ids) == min(5, resolved_count),
                    'filter after top-k or failed-memory backfill')
        else:
            require(len(ids) == 5, 'all arm failed to fill five records')
        if row['arm'] == 'L':
            require(row['renderedStatuses'] == ['resolved' if t['resolved'] else 'unresolved' for t in selected],
                    'incorrect rendered status')
        observations[key] = row
    expected_count = sum(t['eligible'] for t in tasks.values()) * 12
    require(len(observations) == expected_count == rows[-1]['observations'], 'incomplete paired observations')
    for (population, identity), task in tasks.items():
        if not task['eligible']:
            continue
        for seed in (1, 2, 3):
            for left, right in [('A', 'L'), ('S', 'F')]:
                a, b = observations[population, identity, seed, left], observations[population, identity, seed, right]
                require(a['ids'] == b['ids'] and a['precision'] == b['precision'], 'equivalent arms disagree')
    return tasks, observations


def summarize(rows):
    tasks, observations = validate(rows)
    datasets = {}
    for population in ('python', 'java'):
        queries = [t for (p, _), t in tasks.items() if p == population and t['eligible']]
        groups = defaultdict(list)
        per_query = []
        for query in queries:
            arm_means = {arm: statistics.mean(observations[population, query['id'], s, arm]['precision']
                                              for s in (1, 2, 3)) for arm in ('A', 'S', 'F', 'L')}
            delta = arm_means['S'] - arm_means['A']
            groups[query['repo']].append(delta)
            per_query.append(dict(id=query['id'], repo=query['repo'], means=arm_means, difference=delta))
        all_rows = [r for (p, _, _, arm), r in observations.items() if p == population and arm == 'A']
        only_rows = [r for (p, _, _, arm), r in observations.items() if p == population and arm == 'S']
        counts = sum(r['returnedSlots'] for r in all_rows)
        interval = bootstrap(groups) if groups else (0, 0)
        datasets[population] = dict(queries=len(queries), repositories=len(groups),
            all_precision=statistics.mean(q['means']['A'] for q in per_query) if per_query else None,
            resolved_precision=statistics.mean(q['means']['S'] for q in per_query) if per_query else None,
            difference=statistics.mean(q['difference'] for q in per_query) if per_query else None,
            ci95=list(interval), unresolved_occupancy=sum(r['unresolvedSlots'] for r in all_rows) / counts if counts else 0,
            resolved_shortage_observations=sum(r['returnedSlots'] < 5 for r in only_rows),
            all_mean_tokens=statistics.mean(r['tokens'] for r in all_rows) if all_rows else None,
            resolved_mean_tokens=statistics.mean(r['tokens'] for r in only_rows) if only_rows else None,
            by_repository={name: dict(queries=len(values), difference=statistics.mean(values))
                           for name, values in sorted(groups.items())}, per_query=per_query)
    return dict(decision=decision(datasets), datasets=datasets,
                meaning='File-localisation proxy only; no generated lessons, reader, agent resolve rate, or general failure-memory claim.',
                default_change=False, x2_next=decision(datasets) == 'PASS')


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--raw', type=Path, default=HERE / 'raw/observations.jsonl')
    args = parser.parse_args()
    rows = [json.loads(line) for line in args.raw.read_text().splitlines()]
    report = summarize(rows)
    report['raw_sha256'] = hashlib.sha256(args.raw.read_bytes()).hexdigest()
    (HERE / 'decision.json').write_text(json.dumps(report, indent=2, sort_keys=True) + '\n')
    lines = ['# Outcome-filtered prior-task recall', '', '**Decision: ' + report['decision'] + '**', '',
             report['meaning'], '', '| Dataset | Queries / repositories | All precision | Resolved precision | Paired difference [95% CI] | Unresolved slots |',
             '|---|---:|---:|---:|---:|---:|']
    for name, data in report['datasets'].items():
        lines.append(f"| {name} | {data['queries']} / {data['repositories']} | {data['all_precision']:.6f} | "
                     f"{data['resolved_precision']:.6f} | {data['difference']:.6f} "
                     f"[{data['ci95'][0]:.6f}, {data['ci95'][1]:.6f}] | {data['unresolved_occupancy']:.3%} |")
    lines += ['', 'Exact cosine retrieval; top five bounded records. Paired hierarchical bootstrap by repository and query,',
              '10,000 draws, seed 295. Three insertion-order seeds are averaged within a query, not independent replicates.',
              'S/F and A/L equivalence is asserted. The status-rendered arm has no reader and cannot test use of that label.',
              '', 'No production default changes. ' + ('X2 remains the next unperformed experiment.' if report['x2_next']
                      else 'The adoption rule did not pass; X2 is not run.'), '']
    (HERE / 'SUMMARY.md').write_text('\n'.join(lines))


if __name__ == '__main__':
    main()
