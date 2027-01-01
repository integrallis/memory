"""Regenerate summary.json and table.md from pinned committed inputs (#53). No Java or inference."""
import json
from pathlib import Path

from report_v2 import report


def fmt(rows):
    return ', '.join(f"{r['threshold']:.2f}" for r in rows) or 'none'


def emit(result, title):
    s = result['statements']
    lines = [f"# {title}", '',
             f"Statements in the 20 chunks: {s['matched']} matched one published relation, {s['unmatched']} matched none, "
             f"{s['ambiguous']} matched more than one; {len(s['byRelation'])} relations seen.", '',
             '| Cohort | Eligible predicates (#812 / v1 / this) | Supported facts | Orientation-mixed predicates (through an asymmetric relation, A2) | Positive / negative pairs | Thresholds passing the screen | Of those, covered |',
             '|---|---:|---:|---:|---:|---|---|']
    for c in result['cohorts']:
        e, cov, first = c['eligible'], c['coverage'], c['thresholds'][0]
        screen = [r for r in c['thresholds'] if r['screenPass']]
        lines.append(f"| {c['cohort']} | {e['812']} / {e['v1']} / {e['v2']} of {cov['predicates']} | "
                     f"{cov['supportedFacts']} of {cov['facts']} | {cov['orientationMixedPredicates']} ({cov['asymmetricMixedPredicates']}) | "
                     f"{first['mustMergePairs']} / {first['mustNotMergePairs']} | {fmt(screen)} | "
                     f"{fmt([r for r in screen if r['covered']])} |")
    odd = {k: v for k, v in result['inventoryMap'].items() if len(v) != 1 or not v[0].startswith('P')}
    lines += ['', "#812's inventory relations that did not map to exactly one published relation: " +
              (', '.join(f"`{k}` -> {v}" for k, v in odd.items()) or 'none') + '.', '']
    for c in result['cohorts']:
        lines += [f"## {c['cohort']}", '',
                  '| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |',
                  '|---:|---:|---:|---:|---:|---|']
        for r in c['thresholds']:
            recall = '-' if r['mustMergeRecall'] is None else f"{r['mustMergeRecall']:.2f}"
            lines.append(f"| {r['threshold']:.2f} | {r['merges']} | {r['moves']} ({r['movesOfUnlabelledPredicate']}) | "
                         f"{r['forbiddenFusions']} | {recall} | {r['verdict']} |")
        lines.append('')
    return lines


root = Path(__file__).resolve().parent
result = report()
(root / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
lines = []
for key, title in (('frozen', 'Frozen rule'),
                   ('amendmentA1', 'Amendment A1 (post hoc): the most specific prompt wins')):
    lines += emit(result[key], title)
(root / 'table.md').write_text('\n'.join(lines))
