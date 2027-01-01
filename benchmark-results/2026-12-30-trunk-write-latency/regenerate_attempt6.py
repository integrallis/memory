"""Re-derive attempt 6 (option-B build, AMENDMENT-deferral-rerun.md).

Verifies the attempt-6 archive and runs the frozen report.py on its qualification and on attempt
4's, as regenerate_attempt5.py does, then applies the amendment's controls and rules:
- build identity: every fork's /config reports trunkRebuildMaxDeferrals = 3, and the receipt's
  source is the commit that froze the amendment;
- rule 1 (within run) and rule 2 (against attempt 4's median paired p99 ratios), unchanged;
- the rebuild-latency rule: over the three contended forks, the median rebuild p50 and p99 against
  attempt 4's medians times 1.20, with attempt 4's figures re-derived here and checked against
  the ones the amendment states;
- the deferral-lag report, descriptive only, from the per-rebuild lines in each contended fork's
  server log.
"""
import gzip
import json
from pathlib import Path
import statistics
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import regenerate_attempt5 as attempt5
import trunk_rebuild_diagnostic as diagnostic
from trunk_latency_report import require

SOURCE = '01cf944f39ef6befe45935f29b81e4bb675f88dc'
ATTEMPT4 = '8fce49c041199686bb052df9da610d5c742fc91b'
THRESHOLD = 1.20
FROZEN_R4_P50_MS = 747.4
FROZEN_R4_P99_MS = 38098.9


def ms(ns):
    return ns / 1e6


def main():
    _, raw4, result4 = attempt5.derive(HERE / 'attempt-4-ccx33-paged', ATTEMPT4)
    publication, raw, result = attempt5.derive(HERE / 'attempt-6-ccx33-deferral', SOURCE)
    receipt = json.loads(raw['qualify/receipt.json'])
    require(receipt['sourceCommit'] == SOURCE and receipt['status'] == 'pass', 'attempt-6 receipt differs')
    arms = ['baseline', 'contended', 'contended', 'baseline', 'baseline', 'contended']
    for ordinal, arm in enumerate(arms):
        config = json.loads(raw[f'qualify/fork-{ordinal + 1}-{arm}/config.json'])
        require(config.get('trunkRebuildMaxDeferrals') == '3', f'fork {ordinal + 1} did not run the option-B build')
    pilot = json.loads(raw['pilot/capacity.json'])
    host = publication['host']
    print(f"host: {host['type']} {host['location']}, {pilot['hardware']['cpuCount']} CPUs, source {SOURCE[:12]}, "
          'option-B build (deferral bound 3), paged state check')
    print(f"pilot: setup {pilot['setupSeconds']:.1f} s, baseline arm {pilot['armSeconds']['baseline']:.1f} s, "
          f"contended arm {pilot['armSeconds']['contended']:.1f} s; projected {pilot['projectedQualificationSeconds']} s "
          f"against budget {receipt['budgetSeconds']:.0f} s: admitted")
    print('controls: functional control, per-fork state and content checks, summaries and result.json re-derived '
          'by report.py; every fork reports trunkRebuildMaxDeferrals = 3')
    print('fork               method  n    p50 ms   p99 ms  overlap n  rebuilds  rebuild p50 ms  rebuild p99 ms')
    counters = {'baseline': 0, 'contended': 0}
    for ordinal, arm in enumerate(arms):
        summary = result['replicates'][arm][counters[arm]]
        counters[arm] += 1
        rebuild = summary['rebuild']
        for method in ['PUT', 'DELETE']:
            every, overlap = summary[method]['all'], summary[method]['overlap']
            p50 = f"{ms(rebuild['p50Ns']):.1f}" if rebuild['p50Ns'] is not None else '-'
            p99 = f"{ms(rebuild['p99Ns']):.1f}" if rebuild['p99Ns'] is not None else '-'
            print(f"fork-{ordinal + 1}-{arm:<10} {method:<6} {every['count']:>3} {ms(every['p50Ns']):>8.1f} "
                  f"{ms(every['p99Ns']):>8.1f} {overlap['count']:>10} {rebuild['count']:>9} {p50:>15} {p99:>15}")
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
        r6 = result['signal'][method]['medianRatio']
        if r6 <= r4 / THRESHOLD:
            verdict = 'materially reduces contention'
        elif r6 >= r4 * THRESHOLD:
            verdict = 'materially increases contention'
        else:
            verdict = 'no material change detected at this trace length'
        print(f"rule 2, {method}: R4 {r4:.3f}, R6 {r6:.3f}; reduction bound {r4 / THRESHOLD:.3f}, "
              f"increase bound {r4 * THRESHOLD:.3f}: {verdict} (cross-run comparison, two ccx33 instances)")
    contended4 = result4['replicates']['contended']
    r4_p50 = statistics.median(ms(r['rebuild']['p50Ns']) for r in contended4)
    r4_p99 = statistics.median(ms(r['rebuild']['p99Ns']) for r in contended4)
    require(round(r4_p50, 1) == FROZEN_R4_P50_MS and round(r4_p99, 1) == FROZEN_R4_P99_MS,
            'attempt 4 rebuild figures differ from the amendment')
    contended6 = result['replicates']['contended']
    r6_p50 = statistics.median(ms(r['rebuild']['p50Ns']) for r in contended6)
    r6_p99 = statistics.median(ms(r['rebuild']['p99Ns']) for r in contended6)
    # The thresholds the amendment states: attempt 4's medians as stated, times 1.20, to 0.1 ms.
    p50_bound = round(FROZEN_R4_P50_MS * THRESHOLD, 1)
    p99_bound = round(FROZEN_R4_P99_MS * THRESHOLD, 1)
    require(p50_bound == 896.9 and p99_bound == 45718.7, 'thresholds differ from the amendment')
    p50_ok = r6_p50 <= p50_bound
    p99_ok = r6_p99 <= p99_bound
    print(f"rebuild-latency rule: median contended rebuild p50 {r6_p50:.1f} ms against <= {p50_bound:.1f} ms "
          f"({'met' if p50_ok else 'not met'}); median rebuild p99 {r6_p99:.1f} ms against <= {p99_bound:.1f} ms "
          f"({'met' if p99_ok else 'not met'}); rebuilds per contended fork "
          f"{[r['rebuild']['count'] for r in contended6]} (attempt 4: {[r['rebuild']['count'] for r in contended4]})")
    print('rebuild-latency verdict: ' + ('no worse than attempt 4' if p50_ok and p99_ok else 'worse than attempt 4'))
    print('deferral-lag report (descriptive, no rule):')
    for ordinal, arm in enumerate(arms):
        if arm != 'contended':
            continue
        log = raw[f'qualify/fork-{ordinal + 1}-{arm}/server.log'].decode()
        lines = diagnostic.rebuild_lines(log)
        deferred = [line['deferred'] for line in lines]
        forced = [line['forced'] for line in lines]
        print(f"  fork-{ordinal + 1}-{arm}: {len(lines)} rebuild lines; anchors deferred total {sum(deferred)}, "
              f"p50 {statistics.median(deferred) if deferred else 0}, max {max(deferred) if deferred else 0}; "
              f"forced total {sum(forced)}, rebuilds with a forced anchor {sum(1 for f in forced if f)}")


if __name__ == '__main__':
    main()
