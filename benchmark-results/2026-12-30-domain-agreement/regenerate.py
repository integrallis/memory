"""Regenerate the retained safety-screen report without Java, inference or external data."""
import json
from pathlib import Path
from report import report

root = Path(__file__).resolve().parent
result = report(root / 'published-1')
(root / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
names = ['Gemma 3 4B', 'SmolLM3 3B', 'Granite 4.1 3B', 'Qwen3 1.7B', 'Qwen3.5 2B', 'Qwen3.5 4B']
lines = ['| Extraction cohort | Facts | Eligible / observed predicates | Unsupported facts | Positive / negative pairs | Best recovery with zero forbidden fusions | Passing thresholds |',
         '|---|---:|---:|---:|---:|---:|---|']
for name, model in zip(names, result['models']):
    c = model['coverage']; first = model['thresholds'][0]
    positives, negatives = first['mustMergePairs'], first['mustNotMergePairs']
    recovered = max((row['trueFusions'] for row in model['thresholds'] if row['forbiddenFusions'] == 0), default=0)
    best = f'{recovered}/{positives}' if positives and negatives else 'insufficient labels'
    thresholds = ', '.join(f'{value:.2f}' for value in model['passingThresholds']) or 'none'
    lines.append(f"| {name} | {c['facts']} | {c['eligiblePredicates']} / {c['predicates']} | {c['unsupportedFacts']} | {positives} / {negatives} | {best} | {thresholds} |")
(root / 'table.md').write_text('\n'.join(lines) + '\n')
