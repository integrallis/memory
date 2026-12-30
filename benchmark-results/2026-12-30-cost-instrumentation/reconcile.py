#!/usr/bin/env python3
"""Reconcile each completed cell with the local reader's independently written completion log."""
import argparse
import hashlib
import json
from pathlib import Path
import re


def reconcile(raw):
    log = (raw / 'reader.log').read_bytes()
    completions = [tuple(map(int, match)) for match in re.findall(
        rb'\[local-reader\] completion (\d+): (\d+) prompt \+ (\d+) completion tokens,', log)]
    if len(completions) != 45 or [r[0] for r in completions] != list(range(1, 46)):
        raise ValueError('expected exactly 45 ordered successful reader completions')
    cursor = 0
    cells = []
    for dataset, expected in [('longmemeval', 8), ('locomo', 4), ('memoryagentbench', 3)]:
        for replicate in range(1, 4):
            cell = raw / f'{dataset}-r{replicate}'
            status = json.loads((cell / 'status.json').read_text())
            if status.get('status') != 'pass':
                raise ValueError('incomplete cell ' + cell.name)
            results = list((cell / 'results').glob('results_*.json'))
            if len(results) != 1:
                raise ValueError('ambiguous final result ' + cell.name)
            cost = json.loads(results[0].read_text())['cost']
            declared_calls = sum(cost['local_calls_by_role'].values())
            if declared_calls != expected:
                raise ValueError('wrong per-cell call count ' + cell.name)
            subset = completions[cursor:cursor+expected]
            observed = {'calls': len(subset), 'prompt_tokens': sum(r[1] for r in subset),
                        'completion_tokens': sum(r[2] for r in subset)}
            declared = {key: sum(role[key] for role in cost['tokens_by_role'].values())
                        for key in observed}
            if observed != declared:
                raise ValueError('reader-log/token-usage mismatch ' + cell.name)
            cells.append({'cell': cell.name, 'first_completion': cursor+1,
                          'last_completion': cursor+expected, **observed})
            cursor += expected
    return {'decision': 'PASS', 'scope': 'successful local completion calls and API token usage, including preflights',
            'reader_log_sha256': hashlib.sha256(log).hexdigest(), 'total_calls': cursor, 'cells': cells}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('raw', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    args.output.write_text(json.dumps(reconcile(args.raw), indent=2, sort_keys=True) + '\n')


if __name__ == '__main__':
    main()
