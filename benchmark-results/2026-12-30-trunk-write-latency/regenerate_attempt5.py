"""Re-derive attempt 5 (optimistic trunk embedding build, AMENDMENT-optimistic-rerun.md).

Verifies the attempt-5 archive against publication.json and runs the frozen report.py on its
qualification, exactly as regenerate_attempt4.py does for attempt 4. It then applies the
amendment's controls and rules:
- build identity: every fork's captured /config reports trunkEmbeddingMaxAttempts = 3, and the
  receipt's source is the commit that froze the amendment;
- rule 1, the within-run material-signal rule, unchanged;
- rule 2, per method, R5 (this run's median paired p99 ratio) against R4 (attempt 4's, re-derived
  here from attempt 4's archive by the same reporter): a material reduction when R5 <= R4 / 1.20,
  a material increase when R5 >= R4 * 1.20, otherwise no material change detected at this trace
  length.

The dataset is read from $MEMORY_DATASETS/cache/trunk-write-latency/MQuAKE-CF-3k-v2.json
(fetch_data.py).
"""
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE))
import regenerate_attempt4 as attempt4
from trunk_latency_report import require

SOURCE = '6c69d8be216ab7bba2a0f3126e7f87281c9b2872'
THRESHOLD = 1.20


def derive(archive, source):
    """The frozen reporter's result and the qualification files, for one archived attempt."""
    attempt4.ARCHIVE, attempt4.SOURCE = archive, source
    publication, raw = attempt4.unpack()
    import os
    import tempfile
    dataset = Path(os.environ['MEMORY_DATASETS']) / 'cache/trunk-write-latency/MQuAKE-CF-3k-v2.json'
    with tempfile.TemporaryDirectory() as temporary:
        out = Path(temporary) / 'qualify'
        for name, data in raw.items():
            if name.startswith('qualify/'):
                target = out / name[len('qualify/'):]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
        result = attempt4.frozen_report.report(out, dataset)
    return publication, raw, result


def main():
    _, raw4, result4 = derive(HERE / 'attempt-4-ccx33-paged', '8fce49c041199686bb052df9da610d5c742fc91b')
    publication, raw, result = derive(HERE / 'attempt-5-ccx33-optimistic', SOURCE)
    receipt = json.loads(raw['qualify/receipt.json'])
    require(receipt['sourceCommit'] == SOURCE and receipt['status'] == 'pass', 'attempt-5 receipt differs')
    arms = ['baseline', 'contended', 'contended', 'baseline', 'baseline', 'contended']
    for ordinal, arm in enumerate(arms):
        config = json.loads(raw[f'qualify/fork-{ordinal + 1}-{arm}/config.json'])
        require(config.get('trunkEmbeddingMaxAttempts') == '3',
                f'fork {ordinal + 1} did not run the optimistic build')
    pilot = json.loads(raw['pilot/capacity.json'])
    host = publication['host']
    print(f"host: {host['type']} {host['location']}, {pilot['hardware']['cpuCount']} CPUs, source {SOURCE[:12]}, "
          'optimistic trunk embedding build, paged state check')
    print(f"pilot: setup {pilot['setupSeconds']:.1f} s, baseline arm {pilot['armSeconds']['baseline']:.1f} s, "
          f"contended arm {pilot['armSeconds']['contended']:.1f} s; projected {pilot['projectedQualificationSeconds']} s "
          f"against budget {receipt['budgetSeconds']:.0f} s: admitted")
    print('controls: functional control, per-fork state and content checks, summaries and result.json re-derived '
          'by report.py; every fork reports trunkEmbeddingMaxAttempts = 3')
    print('fork               method  n    p50 ms   p99 ms  overlap n  rebuilds  rebuild p50 ms')
    counters = {'baseline': 0, 'contended': 0}
    for ordinal, arm in enumerate(arms):
        summary = result['replicates'][arm][counters[arm]]
        counters[arm] += 1
        for method in ['PUT', 'DELETE']:
            every, overlap, rebuild = summary[method]['all'], summary[method]['overlap'], summary['rebuild']
            print(f"fork-{ordinal + 1}-{arm:<10} {method:<6} {every['count']:>3} {attempt4.ms(every['p50Ns']):>8} "
                  f"{attempt4.ms(every['p99Ns']):>8} {overlap['count']:>10} {rebuild['count']:>9} "
                  f"{attempt4.ms(rebuild['p50Ns']) if rebuild['p50Ns'] is not None else '-':>15}")
    material = False
    for method in ['PUT', 'DELETE']:
        signal = result['signal'][method]
        material = material or signal['material']
        ratios = ', '.join(f'{r:.3f}' for r in signal['pairedP99Ratios'])
        print(f"rule 1, {method}: paired p99 ratios (pairs 1-2, 4-3, 5-6) {ratios}; median "
              f"{signal['medianRatio']:.3f}; material {signal['material']}")
    print('rule 1 verdict: ' + ('material contention signal' if material
                                else 'no material signal detected at this trace length'))
    for method in ['PUT', 'DELETE']:
        r4 = result4['signal'][method]['medianRatio']
        r5 = result['signal'][method]['medianRatio']
        if r5 <= r4 / THRESHOLD:
            verdict = 'materially reduces contention'
        elif r5 >= r4 * THRESHOLD:
            verdict = 'materially increases contention'
        else:
            verdict = 'no material change detected at this trace length'
        print(f"rule 2, {method}: R4 {r4:.3f} (attempt 4), R5 {r5:.3f}; reduction bound {r4 / THRESHOLD:.3f}, "
              f"increase bound {r4 * THRESHOLD:.3f}: {verdict} (cross-run comparison, two ccx33 instances)")


if __name__ == '__main__':
    main()
