"""Verify retained transports and regenerate the accepted evidence-availability comparison."""
import gzip
import hashlib
import json
import os
import tempfile
from pathlib import Path

from report import require, run

ROOT = Path(__file__).resolve().parent
SOURCE = '63a09c3eddc7f4f62316ce6c9a1b4649175d93e7'


def unpack(directory, destination=None):
    manifest = json.loads((directory / 'manifest.json').read_text())
    files = manifest['files']
    require({p.relative_to(directory).as_posix()[:-3] for p in directory.rglob('*.gz')} == set(files), 'transport inventory')
    result = {}
    for name, expected in files.items():
        path = Path(name)
        require(not path.is_absolute() and '..' not in path.parts, 'unsafe transport path')
        packed = (directory / (name + '.gz')).read_bytes()
        require(hashlib.sha256(packed).hexdigest() == expected['gzipSha256'], 'compressed digest')
        raw = gzip.decompress(packed)
        require(len(raw) == expected['bytes'] and hashlib.sha256(raw).hexdigest() == expected['sha256'], 'raw digest')
        result[name] = raw
        if destination is not None:
            target = destination / name
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_bytes(raw)
    return manifest, result


def accepted_receipt(manifest, files):
    receipt = json.loads(files['receipt.json'])
    require(manifest['source'] == SOURCE == receipt['source'], 'measured source')
    require(receipt['nativePopulation'] == {'questions': 119, 'turnOccurrences': 58885, 'goldOccurrences': 253}, 'receipt population')
    attempts = receipt['attempts']
    require(len(attempts) == 3 and [a['replicate'] for a in attempts] == [1, 2, 3], 'attempt inventory')
    require(all(a['exitCode'] == 0 and a['finishedAt'] for a in attempts) and receipt['finishedAt'], 'incomplete wrapper')
    require(set(receipt['instruments']) == {'PROTOCOL.md', 'AMENDMENT-opaque-identifiers.md', 'AMENDMENT-dated-occurrences.md', 'report.py', 'run.py', 'runtime.gradle', 'test_report.py'}, 'instrument inventory')
    for name, digest in receipt['instruments'].items():
        require(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, 'frozen instrument digest')
    return receipt


def regenerate(dataset):
    for name in ('rejected-native-identifiers', 'rejected-collapsed-occurrences'):
        unpack(ROOT / name)
    with tempfile.TemporaryDirectory() as tmp:
        destination = Path(tmp)
        manifest, files = unpack(ROOT / 'published-3', destination)
        receipt = accepted_receipt(manifest, files)
        result = run(destination, dataset)
    result['source'] = receipt['source']
    (ROOT / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| Selector | Entry cap / token budget | Actual links (range; mean) | Any gold turn | All gold turns | Mean gold-turn recall | Matched-k hybrid: any / all | Matched-k ID prefix: any | Within both controls by two points? |',
             '|---|---:|---:|---:|---:|---:|---:|---:|---|']
    for row in result['arms']:
        s, r, p = [row[k] for k in ('selectionScore', 'recallScore', 'prefixScore')]
        lines.append(f"| {row['selector']} | {row['cap']} / {4000 if row['cap'] == 60 else 12800} | {row['minK']}–{row['maxK']}; {row['meanK']:.2f} | {s['any']:.2%} | {s['all']:.2%} | {s['recall']:.2%} | {r['any']:.2%} / {r['all']:.2%} | {p['any']:.2%} | {'yes' if row['withinTwoPoints'] else 'no'} |")
    (ROOT / 'table.md').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    regenerate(Path(os.environ['MEMORY_DATASETS']) / 'cache/longmemeval-s.json')
