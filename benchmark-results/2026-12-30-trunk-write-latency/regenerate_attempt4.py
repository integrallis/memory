"""Re-derive attempt 4 (short plan, paged state check, ccx33) from its archive.

Checks every archived file of attempt-4-ccx33-paged against publication.json (compressed and
original bytes), unpacks the qualification run into a temporary directory and runs the frozen
reporter (report.py) on it with the pinned native dataset. report.py re-checks the run manifest,
the receipt and every frozen document hash (including AMENDMENT-paged-inventory.md), the pilot
admission, the native workload, every fork's idle preflight, configuration, state and content, and
regenerates each fork summary and result.json byte for byte. This prints what it derived.

The dataset is read from $MEMORY_DATASETS/cache/trunk-write-latency/MQuAKE-CF-3k-v2.json
(fetch_data.py puts it there).
"""
import gzip
import hashlib
import json
import os
from pathlib import Path
import sys
import tempfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
ARCHIVE = HERE / 'attempt-4-ccx33-paged'
sys.path.insert(0, str(HERE))
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import report as frozen_report
from trunk_latency_report import require

SOURCE = '8fce49c041199686bb052df9da610d5c742fc91b'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def unpack():
    publication = json.loads((ARCHIVE / 'publication.json').read_text())
    require(publication['source'] == SOURCE and publication['plan'] == 'short' and
            publication['result'] == 'qualification-complete' and
            publication['host']['type'] == 'ccx33', 'attempt identity changed')
    files = publication['files']
    actual = {str(p.relative_to(ARCHIVE)) for p in ARCHIVE.rglob('*') if p.is_file()}
    require(actual == {'publication.json'} | {name + '.gz' for name in files},
            'missing or additional archived files')
    raw = {}
    for name, expected in files.items():
        packed = (ARCHIVE / (name + '.gz')).read_bytes()
        require(sha(packed) == expected['gzipSha256'], 'compressed digest differs: ' + name)
        content = gzip.decompress(packed)
        require(len(content) == expected['bytes'] and sha(content) == expected['sha256'],
                'original bytes differ: ' + name)
        raw[name] = content
    return publication, raw


def ms(ns):
    return f'{ns / 1e6:.1f}'


def main():
    publication, raw = unpack()
    dataset = Path(os.environ['MEMORY_DATASETS']) / 'cache/trunk-write-latency/MQuAKE-CF-3k-v2.json'
    spec = raw['host/spec.txt'].decode()
    require('AMD EPYC' in spec and 'openjdk version "25.' in spec and SOURCE in spec, 'host spec differs')
    pilot = json.loads(raw['pilot/capacity.json'])
    require(pilot['sourceCommit'] == SOURCE and pilot['plan'] == 'short', 'pilot identity differs')
    console = raw['qualify.console'].decode()
    require('exit=0' in console, 'qualification did not exit cleanly')
    with tempfile.TemporaryDirectory() as temporary:
        out = Path(temporary) / 'qualify'
        for name, data in raw.items():
            if name.startswith('qualify/'):
                target = out / name[len('qualify/'):]
                target.parent.mkdir(parents=True, exist_ok=True)
                target.write_bytes(data)
        result = frozen_report.report(out, dataset)
        receipt = json.loads((out / 'receipt.json').read_text())
    arms = ['baseline', 'contended', 'contended', 'baseline', 'baseline', 'contended']
    host = publication['host']
    print(f"host: {host['type']} {host['location']}, {pilot['hardware']['cpuCount']} CPUs, "
          f"source {SOURCE[:12]}, plan short, paged state check")
    print(f"pilot: setup {pilot['setupSeconds']:.1f} s, baseline arm {pilot['armSeconds']['baseline']:.1f} s, "
          f"contended arm {pilot['armSeconds']['contended']:.1f} s (20 warm-up writes each); "
          f"projected {pilot['projectedQualificationSeconds']} s against budget {receipt['budgetSeconds']:.0f} s: admitted")
    print(f"qualification receipt: {receipt['status']}; report.py re-derived every fork summary and result.json")
    print('fork               method  n    p50 ms   p99 ms  overlap n  overlap p99 ms  rebuilds  rebuild p50 ms')
    counters = {'baseline': 0, 'contended': 0}
    for ordinal, arm in enumerate(arms):
        summary = result['replicates'][arm][counters[arm]]
        counters[arm] += 1
        for method in ['PUT', 'DELETE']:
            every, overlap = summary[method]['all'], summary[method]['overlap']
            rebuild = summary['rebuild']
            print(f"fork-{ordinal + 1}-{arm:<10} {method:<6} {every['count']:>3} {ms(every['p50Ns']):>8} "
                  f"{ms(every['p99Ns']):>8} {overlap['count']:>10} "
                  f"{ms(overlap['p99Ns']) if overlap['p99Ns'] is not None else '-':>15} "
                  f"{rebuild['count']:>9} {ms(rebuild['p50Ns']) if rebuild['p50Ns'] is not None else '-':>15}")
    for method in ['PUT', 'DELETE']:
        signal = result['signal'][method]
        ratios = ', '.join(f'{r:.3f}' for r in signal['pairedP99Ratios'])
        print(f"{method}: paired p99 ratios (pairs 1-2, 4-3, 5-6) {ratios}; median {signal['medianRatio']:.3f}; "
              f"material {signal['material']}")
    material = any(result['signal'][m]['material'] for m in ['PUT', 'DELETE'])
    print('decision rule (contended p99 above baseline in all three pairs and median paired ratio >= 1.20 '
          f"for at least one method): {'material contention signal' if material else 'no material signal detected at this trace length'}")


if __name__ == '__main__':
    main()
