"""Verify retained transport and regenerate native-session tier and expansion diagnostics."""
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
SOURCE = 'b25ccfaae2ad77d88d81a9770c0eec30432fe838'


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
    require(set(receipt['instruments']) == {'PROTOCOL.md', 'prepare.py', 'report.py', 'run.py', 'runtime.gradle', 'test_prepare.py', 'test_report.py'}, 'instrument inventory')
    for name, digest in receipt['instruments'].items():
        require(hashlib.sha256((ROOT / name).read_bytes()).hexdigest() == digest, 'frozen instrument digest')
    for n in (1, 2, 3):
        meta = json.loads(files[f'replicate-{n}/run.json'])
        require(meta['inputSha256'] == receipt['nativeInputSha256'], 'input digest')
        require(meta['completedCases'] == 1654 and meta['finishedAt'], 'complete replica')
        require(meta['tokenizer'] == 'org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1', 'tokenizer identity')
        require(meta['estimator'] == 'ceil(UTF-16-code-units/4)', 'estimator identity')
        require(meta['maxHeapBytes'] == 4 * 1024**3, 'bounded heap')
    return receipt


def regenerate(dataset):
    with tempfile.TemporaryDirectory() as tmp:
        destination = Path(tmp)
        manifest, files = unpack(ROOT / 'published-1', destination)
        receipt = accepted_receipt(manifest, files)
        native = destination / 'native.jsonl'
        counts = prepare.write(dataset, native)
        with native.open('rb') as stream:
            require(hashlib.file_digest(stream, 'sha256').hexdigest() == receipt['nativeInputSha256'], 'native reconstruction')
        require(counts == receipt['nativePopulation'], 'native population')
        result = report(destination, dataset)
    result['source'] = receipt['source']
    (ROOT / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| Dataset | Arm | Estimated budget | Cases/replica | Any gold citation | Full gold before | Full gold after | Calls | Actual initial tokens | Additional expansion tokens | Actual overrun fraction |',
             '|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|']
    for row in result['rows']:
        lines.append(f"| {row['dataset']} | {row['arm']} | {row['budget']} | {row['casesPerReplica']} | {row['anyCitation']:.4f} | {row['fullAnyBefore']:.4f} | {row['fullAnyAfter']:.4f} | {row['expansionCalls']:.2f} | {row['actualTokens']:.1f} | {row['expansionTokens']:.1f} | {row['actualOverrun']:.4f} |")
    (ROOT / 'table.md').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    regenerate(Path(os.environ['MEMORY_DATASETS']) / 'cache')
