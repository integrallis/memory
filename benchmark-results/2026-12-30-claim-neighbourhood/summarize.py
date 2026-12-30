"""Reconcile retained JMH observations and the predeclared component adoption rule."""
import hashlib
import json
import math
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCE = 'f2640424d98e99d67895791db15d688f5303c305'


def summarize(root=HERE):
    raw = root / 'raw'
    manifest = json.loads((raw / 'publication.json').read_text())
    for name, expected in manifest.items():
        assert hashlib.sha256((raw / name).read_bytes()).hexdigest() == expected['published_sha256'], name
    host = json.loads((raw / 'host.json').read_text())
    assert host['source'] == SOURCE
    for field, name in [('protocol_sha256', 'PROTOCOL.md'),
                        ('amendment_sha256', 'AMENDMENT-idle-preflight.md'),
                        ('ci_host_amendment_sha256', 'AMENDMENT-ci-host.md')]:
        assert hashlib.sha256((root / name).read_bytes()).hexdigest() == host[field]
    for prefix in ['preflight-initial', 'preflight-before-timing']:
        samples = sorted(raw.glob(prefix + '-sample-*.json'),
                         key=lambda p: int(p.stem.rsplit('-', 1)[1]))
        assert samples
        final = json.loads(samples[-1].read_text())
        assert len(final['idle_percent']) == 4 and min(final['idle_percent'][-3:]) >= 90
        assert final['active_workload_pids'] == [] and final['free_bytes'] >= 2 * 1024**3
    expected_walks = "[anchor:[00000], anchor:[00000, 00001], anchor:[00002], anchor:[00002, 00003]]"
    oracle = [line for line in (raw / 'oracle.log').read_text().splitlines() if not line.startswith('WARNING:')]
    assert oracle == [f'{n} {expected_walks} {expected_walks}' for n in [100, 1000, 10000]]
    rows = []
    for invocation, arm in enumerate(['full', 'indexed', 'indexed', 'full'], 1):
        cells = json.loads((raw / f'{invocation}-{arm}.json').read_text())
        assert [c['params'] for c in cells] == [{'count': str(n), 'route': arm} for n in [100, 1000, 10000]]
        for cell in cells:
            assert cell['forks'] == 3 and cell['threads'] == 1 and cell['mode'] == 'avgt'
            assert cell['warmupIterations'] == 3 and cell['measurementIterations'] == 5
            assert cell['warmupTime'] == cell['measurementTime'] == '1 s'
            assert '-Xmx1g' in cell['jvmArgs']
            metric = cell['primaryMetric']
            assert metric['scoreUnit'] == 'us/op'
            observations = metric['rawData']
            assert len(observations) == 3 and all(len(fork) == 5 for fork in observations)
            assert all(math.isfinite(v) and v > 0 for fork in observations for v in fork)
            mean = sum(v for fork in observations for v in fork) / 15
            assert math.isclose(mean, metric['score'], rel_tol=1e-12)
            allocation = cell['secondaryMetrics']['gc.alloc.rate.norm']
            assert allocation['scoreUnit'] == 'B/op'
            rows.append({'invocation': invocation, 'arm': arm, 'records': int(cell['params']['count']),
                         'mean_us': metric['score'], 'jmh_confidence_us': metric['scoreConfidence'],
                         'allocation_bytes': allocation['score']})
    large = {r['invocation']: r['mean_us'] for r in rows if r['records'] == 10000}
    passed = large[2] < large[1] and large[3] < large[4]
    return {'source': SOURCE, 'gate': 'pass' if passed else 'fail', 'rows': rows,
            'scope': 'same-host sparse-neighbourhood component comparison; no server latency claim'}


def main():
    result = summarize()
    (HERE / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| invocation | arm | records | mean µs | JMH interval µs | allocated B/op |',
             '|---|---|---:|---:|---:|---:|']
    for r in result['rows']:
        lo, hi = r['jmh_confidence_us']
        lines.append(f"| {r['invocation']} | {r['arm']} | {r['records']} | {r['mean_us']:.3f} | [{lo:.3f}, {hi:.3f}] | {r['allocation_bytes']:.1f} |")
    lines += ['', 'Frozen adoption rule: **' + result['gate'].upper() + '**.', '']
    (HERE / 'table.md').write_text('\n'.join(lines))


if __name__ == '__main__':
    main()
