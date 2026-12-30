"""Verify both attempts and regenerate budget-slice delivery metrics from native inputs."""
import gzip
import hashlib
import json
import os
import tempfile
from pathlib import Path

from report import report
import prepare


def require(condition, message):
    if not condition:
        raise ValueError(message)

ROOT = Path(__file__).resolve().parent
SOURCE = '5350775763cc559739d96cb525a4a59f16ca52ba'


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
    require(manifest['status'] == 'completed-and-independently-reconciled', 'accepted status')
    require(manifest['source'] == SOURCE == receipt['source'], 'measured source')
    attempts = receipt['attempts']
    require(len(attempts) == 3 and [a['replicate'] for a in attempts] == [1, 2, 3], 'attempt inventory')
    require(all(a['exitCode'] == 0 and a['finishedAt'] for a in attempts) and receipt['finishedAt'], 'incomplete wrapper')
    require(set(receipt['instruments']) == {'AMENDMENT-full-digests.md', 'PROTOCOL.md', 'prepare.py', 'report.py', 'run.py', 'runtime.gradle', 'test_report.py'}, 'instrument inventory')
    for name, digest in receipt['instruments'].items():
        require(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, 'frozen instrument digest')
    require(set(receipt['policies']) == {p.name for p in (ROOT / 'policies').glob('*.properties')}, 'policy inventory')
    for name, digest in receipt['policies'].items():
        require(hashlib.sha256((ROOT / 'policies' / name).read_bytes()).hexdigest() == digest, 'frozen policy digest')
    for n in (1, 2, 3):
        meta = json.loads(files[f'replicate-{n}/run.json'])
        require(meta['inputSha256'] == receipt['nativeInputSha256'], 'input digest')
        require(meta['completedCases'] == 1654 and meta['finishedAt'], 'complete replica')
        require(meta['tokenizer'] == 'org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1', 'tokenizer identity')
        require(meta['retrieval'] == 'lexical floor=0.00 overFetch=4 rrfK=1 recency=off diversity=off', 'retrieval settings')
    return receipt


def regenerate(dataset):
    # Retain and verify the failed run; it contributes no scores.
    rejected, _ = unpack(ROOT / 'rejected-truncated-digests')
    require(rejected['status'] == 'rejected' and rejected['source'] == 'dc9014b2faa84ddfd4a500bc697ddc4e63cafc01', 'rejected attempt')
    with tempfile.TemporaryDirectory() as tmp:
        destination = Path(tmp)
        manifest, files = unpack(ROOT / 'published-2', destination)
        receipt = accepted_receipt(manifest, files)
        native = destination / 'native.jsonl'
        counts = prepare.write(dataset, native)
        with native.open('rb') as stream:
            require(hashlib.file_digest(stream, 'sha256').hexdigest() == receipt['nativeInputSha256'], 'native reconstruction')
        require(counts == receipt['nativePopulation'], 'native population')
        result = report(destination, dataset)
    result['source'] = receipt['source']
    (ROOT / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| Dataset | Arm | Budget | Cases | Any gold source | All gold sources | Any delta | Mean combined tokens | Empty |',
             '|---|---|---:|---:|---:|---:|---:|---:|---:|']
    for row in result['rows']:
        if row['intent'] != 'ALL':
            continue
        lines.append(f"| {row['dataset']} | {row['arm']} | {row['budget']} | {row['cases']} | {row['anyGold']:.4f} | {row['allGold']:.4f} | {row['anyDelta']:+.4f} | {row['totalTokens']:.1f} | {row['empty']:.4f} |")
    (ROOT / 'table.md').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    regenerate(Path(os.environ['MEMORY_DATASETS']) / 'cache')
