"""Verify the complete retained failed attempt without claiming qualification."""
import gzip
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent / 'attempt-1-github'


def require(condition, message):
    if not condition:
        raise ValueError(message)


def verify():
    publication = json.loads((HERE / 'publication.json').read_text())
    require(publication['run'] == 52749657833 and
            publication['source'] == '3ae8cdd1f7bee57f7df113d1eaf616894ba6e3e7' and
            publication['result'] == 'incomplete-deadline', 'attempt identity changed')
    files = publication['files']
    actual = {str(p.relative_to(HERE)) for p in HERE.rglob('*') if p.is_file()}
    require(actual == {'publication.json'} | {name + '.gz' for name in files},
            'missing or additional archived files')
    raw = {}
    for name, expected in files.items():
        packed = (HERE / (name + '.gz')).read_bytes()
        require(hashlib.sha256(packed).hexdigest() == expected['gzipSha256'],
                'compressed digest differs: ' + name)
        content = gzip.decompress(packed)
        require(len(content) == expected['bytes'] and
                hashlib.sha256(content).hexdigest() == expected['sha256'],
                'original bytes differ: ' + name)
        raw[name] = content
    manifest = json.loads(raw['manifest.json'])
    require(manifest == {name: item['sha256'] for name, item in files.items()
                         if name != 'manifest.json'}, 'original manifest differs')
    receipt = json.loads(raw['receipt.json'])
    require(receipt['sourceCommit'] == publication['source'] and
            receipt['status'] == 'failed' and receipt['failureType'] == 'TimeoutError' and
            receipt['budgetSeconds'] == 13320, 'failed-attempt receipt differs')
    require('result.json' not in raw, 'failed attempt cannot carry a qualifying result')
    require(len(raw['fork-1-baseline/writes.jsonl'].splitlines()) == 1020 and
            len(raw['fork-2-contended/writes.jsonl'].splitlines()) == 137,
            'partial workload counts differ')


if __name__ == '__main__':
    verify()
