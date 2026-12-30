"""Verify retained transports and regenerate correction delivery and budget outcomes."""
import gzip
import hashlib
import json
import os
import tempfile
from pathlib import Path

from report import require, run

ROOT = Path(__file__).resolve().parent
SOURCE = '6e39b202c55a58a6f86475e744460dcb007fbb3b'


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
    require(receipt['nativePopulation'] == {'counterfact': 21919, 'mquake-t': 1868}, 'receipt population')
    attempts = receipt['attempts']
    require(len(attempts) == 3 and [a['replicate'] for a in attempts] == [1, 2, 3], 'attempt inventory')
    require(all(a['exitCode'] == 0 and a['finishedAt'] for a in attempts) and receipt['finishedAt'], 'incomplete wrapper')
    require(set(receipt['instruments']) == {'PROTOCOL.md', 'report.py', 'run.py', 'runtime.gradle', 'sources.json', 'test_report.py'}, 'instrument inventory')
    for name, digest in receipt['instruments'].items():
        require(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, 'frozen instrument digest')
    return receipt


def regenerate(dataset):
    with tempfile.TemporaryDirectory() as tmp:
        destination = Path(tmp)
        manifest, files = unpack(ROOT / 'published-1', destination)
        receipt = accepted_receipt(manifest, files)
        result = run(destination, dataset)
    result['source'] = receipt['source']
    (ROOT / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| Dataset | Switch | Budget | Cases | Recall includes successor | Both fit | Old only, flagged | Old only, unflagged | Empty | Budget violations |',
             '|---|---|---:|---:|---:|---:|---:|---:|---:|---:|']
    for row in result['arms']:
        lines.append(f"| {row['dataset']} | {'on' if row['enabled'] else 'off'} | {row['budget']} | {row['cases']} | {row['successorDelivered']} | {row['pair']} | {row['missingSuccessorFlag']} | {row['unflaggedHistorical']} | {row['empty']} | {row['budgetViolations']} |")
    (ROOT / 'table.md').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    regenerate(Path(os.environ['MEMORY_DATASETS']) / 'cache/current-version-qualification')
