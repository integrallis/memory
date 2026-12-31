"""Size the short plan's detectable effect by resampling the only complete no-contention fork.

Input: attempt-1-github/fork-1-baseline/writes.jsonl (1,000 measured writes, 500 per method, on a
standard GitHub runner). It is used here only as a no-effect latency shape; its absolute times are
not a result and never enter qualification.

Model: every fork is an independent draw, with replacement, of n writes per method from that
fork. Contended forks have their latencies multiplied by k. The unchanged decision rule
(trunk_latency_report.material_signal over three pairs) is applied to each simulated run.
Reported: the probability that the rule declares a material signal, per k, for the original
(n=500) and short (n=100) plans. Limits: one host's baseline shape, independent draws (no drift
within a fork), and a multiplicative effect; a contention effect that hits only some writes is a
different shape and is not covered.
"""
import gzip
import json
from pathlib import Path
import random
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent.parent / 'memory-bench/harness'))
from trunk_latency_report import distribution, material_signal

TRIALS = 1000
SEED = 656
FACTORS = [1.0, 1.1, 1.2, 1.5, 2.0, 3.0, 5.0, 10.0]


def baseline():
    rows = [json.loads(line) for line in
            gzip.decompress((HERE / 'attempt-1-github/fork-1-baseline/writes.jsonl.gz').read_bytes()).splitlines()]
    measured = [r for r in rows if r['phase'] == 'measured']
    assert len(measured) == 1000
    return {m: [r['endNs'] - r['startNs'] for r in measured if r['method'] == m] for m in ['PUT', 'DELETE']}


def fork(rng, pool, n, factor):
    return {m: {'all': distribution([round(factor * x) for x in rng.choices(values, k=n)])}
            for m, values in pool.items()}


def pass_rate(pool, n, factor):
    rng = random.Random(f'{SEED}-{n}-{factor}')
    passed = 0
    for _ in range(TRIALS):
        base = [fork(rng, pool, n, 1.0) for _ in range(3)]
        cont = [fork(rng, pool, n, factor) for _ in range(3)]
        signal = material_signal(base, cont)
        passed += any(signal[m]['material'] for m in ['PUT', 'DELETE'])
    return passed / TRIALS


def main():
    pool = baseline()
    print(f'trials per cell: {TRIALS}; seed {SEED}; pool 500 PUT + 500 DELETE (attempt-1 baseline fork)')
    print('k (contended multiplier) | original n=500/method | short n=100/method')
    for factor in FACTORS:
        print(f'{factor:.2f} | {pass_rate(pool, 500, factor):.3f} | {pass_rate(pool, 100, factor):.3f}')


if __name__ == '__main__':
    main()
