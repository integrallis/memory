"""Native published-claim workload for the frozen trunk write-latency experiment."""
import argparse
import hashlib
import json
from pathlib import Path

SOURCE_SHA256 = 'f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e'


def derive(cases):
    seen, rows = {}, []
    for case in cases:
        for ordinal, rewrite in enumerate(case['requested_rewrite']):
            try:
                subject, predicate, prompt, question = (rewrite[k] for k in ['subject', 'relation_id', 'prompt', 'question'])
                original, updated = rewrite['target_true']['str'], rewrite['target_new']['str']
                if not all(isinstance(s, str) and s.strip() for s in
                           [subject, predicate, prompt, question, original, updated]) or prompt.count('{}') != 1:
                    raise ValueError('incomplete native rewrite')
            except (KeyError, TypeError) as error:
                raise ValueError('incomplete native rewrite') from error
            key = subject, predicate
            if key in seen:
                if seen[key] != original: raise ValueError('conflicting repeated original target')
                continue
            seen[key] = original
            rows.append({'id': f'claim-{len(rows):07d}', 'nativeId': f"case{case['case_id']}/rewrite{ordinal}",
                         'subject': subject, 'predicate': predicate, 'object': original,
                         'updatedObject': updated, 'text': prompt.replace('{}', subject) + ' ' + original,
                         'updatedText': question + ' ' + original})
    return rows


def trace(rows, warmup=20, measured=1000):
    if warmup < 0 or measured < 1 or len(rows) < warmup + measured:
        raise ValueError('insufficient native claims for the complete trace')
    if any(row['text'] == row['updatedText'] for row in rows[:warmup + measured:2]):
        raise ValueError('PUT must change text')
    return [dict(row, ordinal=i, phase='warmup' if i < warmup else 'measured',
                 method='PUT' if i % 2 == 0 else 'DELETE')
            for i, row in enumerate(rows[:warmup + measured])]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('source', type=Path)
    parser.add_argument('output', type=Path)
    args = parser.parse_args()
    raw = args.source.read_bytes()
    if hashlib.sha256(raw).hexdigest() != SOURCE_SHA256: raise ValueError('published source differs')
    cases = json.loads(raw)
    rows = derive(cases)
    if len(cases) != 3000 or len(rows) != 2764 or len({r['subject'] for r in rows}) != 2580:
        raise ValueError('native population changed')
    result = {'sourceSha256': SOURCE_SHA256, 'cases': len(cases), 'claims': rows, 'trace': trace(rows)}
    with args.output.open('x') as out: json.dump(result, out, indent=2, sort_keys=True); out.write('\n')


if __name__ == '__main__': main()
