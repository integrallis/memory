"""Re-derive agreement from complete retained verdicts; no model or network calls."""
import hashlib
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
from vendor_judge import parse_verdict

MODELS = ['gpt-4o-2024-08-06', 'gpt-5-2025-08-07']
TYPES = ['knowledge-update', 'multi-session', 'single-session-assistant',
         'single-session-preference', 'single-session-user', 'temporal-reasoning']


def require(condition, message):
    if not condition: raise ValueError(message)


def matrix(pairs):
    require(pairs, 'empty verdict population')
    cells = {'bothYes': 0, 'officialYesVendorNo': 0, 'officialNoVendorYes': 0, 'bothNo': 0}
    for official, vendor in pairs:
        require(type(official) is bool and type(vendor) is bool, 'verdict must be boolean')
        cell = ('bothYes' if vendor else 'officialYesVendorNo') if official else (
            'officialNoVendorYes' if vendor else 'bothNo')
        cells[cell] += 1
    n = len(pairs)
    official = cells['bothYes'] + cells['officialYesVendorNo']
    vendor = cells['bothYes'] + cells['officialNoVendorYes']
    return {'n': n, 'counts': cells, 'agreement': round((cells['bothYes'] + cells['bothNo']) / n, 12),
            'officialYesRate': round(official / n, 12), 'vendorYesRate': round(vendor / n, 12),
            'deltaPoints': round(100 * (vendor - official) / n, 12)}


def join(original, vendor):
    by_id = {r['question_id']: r for r in original}
    require(len(by_id) == len(original) and by_id, 'duplicate or empty official population')
    require(len(vendor) == len(original) and len({r['question_id'] for r in vendor}) == len(vendor),
            'missing or duplicated vendor rows')
    require({r['question_id'] for r in vendor} == set(by_id), 'vendor IDs differ')
    result = []
    for row in vendor:
        old = by_id[row['question_id']]
        require(type(old['label']) is bool and type(old['abstention']) is bool and
                type(row['official']) is bool and type(row['vendor']) is bool, 'non-boolean labels')
        require(row['official'] == old['label'], 'official label changed')
        require(row['question_type'] == old['question_type'] and old['question_type'] in TYPES,
                'question type changed')
        require(old['abstention'] == ('_abs' in row['question_id']), 'abstention flag differs')
        require(isinstance(row['vendor_raw'], str) and parse_verdict(row['vendor_raw']) == row['vendor'],
                'raw judge output disagrees with its retained verdict')
        result.append((old['question_type'], old['abstention'], old['label'], row['vendor']))
    return result


def slices(rows):
    result = {'overall': matrix([(r[2], r[3]) for r in rows])}
    for kind in TYPES:
        result[kind] = matrix([(r[2], r[3]) for r in rows if r[0] == kind])
    result['abstention-overlapping'] = matrix([(r[2], r[3]) for r in rows if r[1]])
    require(sum(result[t]['n'] for t in TYPES) == result['overall']['n'], 'types do not partition rows')
    return result


def report():
    inputs = json.loads((HERE / 'inputs.json').read_text())
    for name, expected in inputs.items():
        require(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == expected, 'pinned input changed: ' + name)
    output = {'kind': 'retrospective-verdict-agreement', 'originalJudge': MODELS[0],
              'models': {}, 'inputSha256': inputs,
              'limitations': ['Official labels are another model, not human truth.',
                              'GPT-5 changes both model and prompt versus the baseline.',
                              'Repeated answers share the same 500 questions; pooled rows are not independent.',
                              'These deltas apply to the retained Memory answers, not arbitrary vendor tables.',
                              'LoCoMo has not been re-judged by this audit.']}
    for model in MODELS:
        reps, all_rows = {}, []
        for r in range(1, 4):
            directory = ROOT / f'benchmark-results/2026-11-01-w1.2-longmemeval-judged/raw/r{r}-cpx62'
            originals = list(directory.glob('results_*.json'))
            require(len(originals) == 1, 'ambiguous official result')
            baseline = json.loads(originals[0].read_text())
            require(baseline['judge_model'] == MODELS[0] and baseline['question_failures'] == 0,
                    'official judge or completion differs')
            require(len(baseline['rows']) == 500, 'official population is not complete')
            path = ROOT / f'benchmark-results/2026-11-02-g9-judge-leniency/raw/rejudged_{model}_judged_lme-s-judged-r{r}.jsonl'
            rows = join(baseline['rows'], [json.loads(line) for line in path.read_text().splitlines()])
            require(sum(row[1] for row in rows) == 30, 'abstention population differs')
            reps[f'r{r}'] = slices(rows)
            all_rows.extend(rows)
        output['models'][model] = {'comparison': 'prompt change' if model == MODELS[0] else 'model and prompt change',
                                   'replicates': reps, 'pooled': slices(all_rows)}
    return output


def table(result):
    lines = ['# Agreement on the retained E112 answers', '',
             'Counts compare the official GPT-4o verdict with the named vendor-prompt verdict.',
             'Abstention overlaps the six question types. These are agreement cells, not human-labelled error rates.', '']
    for model, values in result['models'].items():
        lines += [f'## {model}: {values["comparison"]}', '',
                  '| slice (pooled three replicates) | n | both yes | official yes / vendor no | official no / vendor yes | both no | agreement % | delta points |',
                  '|---|---:|---:|---:|---:|---:|---:|---:|']
        for kind, m in values['pooled'].items():
            c=m['counts']
            lines.append(f'| {kind} | {m["n"]} | {c["bothYes"]} | {c["officialYesVendorNo"]} | {c["officialNoVendorYes"]} | {c["bothNo"]} | {100*m["agreement"]:.2f} | {m["deltaPoints"]:+.2f} |')
        lines.append('')
    return '\n'.join(lines)


if __name__ == '__main__':
    result = report()
    (HERE / 'results.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    (HERE / 'table.md').write_text(table(result))
