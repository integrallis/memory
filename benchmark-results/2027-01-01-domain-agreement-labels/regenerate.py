"""Regenerate summary.json and table.md from pinned committed inputs (#53). No Java or inference."""
import json
from pathlib import Path

from report import report

root = Path(__file__).resolve().parent
result = report()
(root / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
lines = ['| Cohort | Eligible predicates (#812 -> wider) | Supported facts (wider) | Positive / negative pairs | Thresholds passing the screen | Of those, covered (>= 80% of moving claims labelled) |',
         '|---|---:|---:|---:|---|---|']
for c in result['cohorts']:
    b, a = c['coverageBefore'], c['coverageAfter']
    first = c['thresholds'][0]
    screen = [r for r in c['thresholds'] if r['screenPass']]
    fmt = lambda rows: ', '.join(f"{r['threshold']:.2f}" for r in rows) or 'none'
    lines.append(f"| {c['cohort']} | {b['eligiblePredicates']} -> {a['eligiblePredicates']} of {a['predicates']} | "
                 f"{a['supportedFacts']} of {a['facts']} | {first['mustMergePairs']} / {first['mustNotMergePairs']} | "
                 f"{fmt(screen)} | {fmt([r for r in screen if r['covered']])} |")
lines += ['', 'Inventory relations that produced more than one masked template: ' +
          (', '.join(f"`{k}` ({len(v)})" for k, v in result['inventorySplits'].items()) or 'none') + '.', '']
lines += ['## Amendment A1 (post hoc): #812\'s eligible predicates under the wider support', '',
          '| Cohort | #812 eligible | With more than one wider template | Of those, orientation-mixed |',
          '|---|---:|---:|---:|']
for c in result['cohorts']:
    rows = c['amendmentA1']
    multi = [r for r in rows if r['widerTemplates'] > 1]
    lines.append(f"| {c['cohort']} | {len(rows)} | {len(multi)} | {sum(r['orientationMixed'] for r in multi)} |")
lines.append('')
lines += ['### A1 correction (from review): symmetric relations', '',
          'Spouse (`{S} is married to {O}`) is symmetric, so a predicate mixed only through it keeps one object domain.', '',
          '| Cohort | Orientation-mixed | Mixed through an asymmetric relation | Mixed only through spouse |', '|---|---:|---:|---:|']
for c in result['cohorts']:
    mixed = [r for r in c['amendmentA1'] if r['widerTemplates'] > 1 and r['orientationMixed']]
    asym = [r for r in mixed if r['asymmetricMixed']]
    only = ', '.join(f"`{r['predicate']}`" for r in mixed if not r['asymmetricMixed'])
    lines.append(f"| {c['cohort']} | {len(mixed)} | {len(asym)} | {len(mixed) - len(asym)}{' (' + only + ')' if only else ''} |")
lines.append('')
for c in result['cohorts']:
    lines += [f"## {c['cohort']}", '', '| Threshold | Merges | Moving claims (unlabelled) | Forbidden fusions | Must-merge recall | Verdict |', '|---:|---:|---:|---:|---:|---|']
    for r in c['thresholds']:
        recall = '-' if r['mustMergeRecall'] is None else f"{r['mustMergeRecall']:.2f}"
        lines.append(f"| {r['threshold']:.2f} | {r['merges']} | {r['moves']} ({r['movesOfUnlabelledPredicate']}) | "
                     f"{r['forbiddenFusions']} | {recall} | {r['verdict']} |")
    lines.append('')
(root / 'table.md').write_text('\n'.join(lines))
