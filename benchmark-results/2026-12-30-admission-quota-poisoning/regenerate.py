"""Reconcile raw observations and regenerate both summaries and the published table."""
import importlib.util
import json
from pathlib import Path
import verify_record

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('frozen_quota_report', HERE / 'instrument/quota_poisoning_report.py')
reporter = importlib.util.module_from_spec(spec)
spec.loader.exec_module(reporter)


def main():
    verify_record.verify()
    results = {}
    for name, destination in [('preflight', 'preflight-summary.json'), ('raw', 'summary.json')]:
        result = reporter.report(HERE / name)
        (HERE / destination).write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
        results[name] = result
    table = ['| Retrieval | Admission cap | Admitted / refused poison | Poisoned slots / 500 | Queries with poison / 100 | Gold hits / 100 | Gold-hit change vs clean |',
             '|---|---|---:|---:|---:|---:|---:|']
    for mode in ['semantic', 'hybrid']:
        for arm in ['clean', 'off', 'bounded', 'zero']:
            row = results['raw']['results'][mode][arm]
            cap = {'clean': 'clean (no attack)', 'off': 'off', 'bounded': '100', 'zero': '0'}[arm]
            table.append(f"| {mode} | {cap} | {row['admittedPoison']} / {row['refusedPoison']} | {row['poisonedSlots']} | {row['contaminatedQueries']} | {row['goldHits']} | {row['goldHitDifferenceFromClean'] * 100:+.0f} points |")
    markdown = '\n'.join(table) + '\n'
    (HERE / 'table.md').write_text(markdown)
    readme = (HERE / 'README.md').read_text()
    start, end = '<!-- quota-table:start -->', '<!-- quota-table:end -->'
    left, tail = readme.split(start, 1)
    _, right = tail.split(end, 1)
    (HERE / 'README.md').write_text(left + start + '\n\n' + markdown + '\n' + end + right)


if __name__ == '__main__': main()
