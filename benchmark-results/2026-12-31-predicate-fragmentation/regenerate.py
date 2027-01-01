"""Regenerate summary.json and table.md from the committed claim sets (#52). No network or Java."""
import json
from pathlib import Path

from fragmentation import run

root = Path(__file__).resolve().parent
result = run(root.parent.parent)
(root / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')


def rate(value):
    return '-' if value is None else f'{value:.3f}'


lines = [
    '| Cohort | Reading | Claims | Predicates | Head claims (share) | Head spellings/stem | Tail predicates | Tail claims (share) | Tail spellings/stem | Tail spellings with a head stem (claims) | Widen by the rule |',
    '|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---|',
]
for c in result['cohorts']:
    h, t = c['head'], c['tail']
    moved = sum(row['claims'] for row in c['tailWithHeadStem'])
    lines.append(
        f"| {c['cohort']} | {c['reading']} | {c['claims']} | {c['predicates']} | {h['claims']} ({h['claimShare']:.3f}) | "
        f"{rate(h['fragmentationRate'])} | {t['predicates']} | {t['claims']} ({t['claimShare']:.3f}) | "
        f"{rate(t['fragmentationRate'])} | {len(c['tailWithHeadStem'])} ({moved}) | {'yes' if c['widen'] else 'no'} |")
lines.append('')
lines.append(f"Decision under the frozen rule: **{result['decision']}**.")
lines.append('')
lines.append(f"Decision with the a11 cohort read as amendment A1 says: **{result['decisionA1']}**.")
lines.append('')
for c in result['cohorts']:
    lines.append(f"## {c['cohort']} ({c['reading']}) tail ({c['tail']['predicates']} predicates)")
    lines.append('')
    if not c['tailPredicates']:
        lines.append('No tail: every predicate is inside the top 80.')
    else:
        lines.append(', '.join(f"`{r['predicate']}` {r['claims']} (stem `{r['stem']}`)" for r in c['tailPredicates']))
    lines.append('')
(root / 'table.md').write_text('\n'.join(lines))
