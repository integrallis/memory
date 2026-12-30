"""Reconcile retained input preparation and retrieval; new runs need a new record."""
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCE = '9412c930503e30c514be7812d33909dc5ff92fa0'


def verify():
    raw = HERE / 'raw'
    for name, expected in {
        'observations.jsonl': '087d76cd8b66ca846438f6f0d40ae08ea27a3afbc5b516944cc704cd5fdfac55',
        'input-preparation.json': 'da984875824b406f16c43ff5328b28913f53280c26cc6665efaa904e4433c7cb',
    }.items():
        if hashlib.sha256((raw / name).read_bytes()).hexdigest() != expected:
            raise ValueError('retained measurement changed: ' + name)
    prep = json.loads((raw / 'input-preparation.json').read_text())
    with (raw / 'observations.jsonl').open() as stream:
        start = json.loads(next(stream))
    if prep['sourceCommit'] != SOURCE or start['sourceCommit'] != SOURCE:
        raise ValueError('measured source changed')
    for key in ['model', 'dimension', 'prefixes', 'cacheSha256']:
        if prep[key] != start[key]:
            raise ValueError('preparation/retrieval mismatch: ' + key)
    for source, digest in prep['datasets'].items():
        if start['datasets'][source]['sha256'] != digest:
            raise ValueError('prepared different data')
    publication = json.loads((raw / 'publication.json').read_text())
    if set(publication['logs']) != {p.name for p in raw.glob('*.log')}:
        raise ValueError('unaccounted console log')
    for name, hashes in publication['logs'].items():
        if Path(name).name != name:
            raise ValueError('invalid log path')
        if hashlib.sha256((raw / name).read_bytes()).hexdigest() != hashes['published_sha256']:
            raise ValueError('published log changed')


if __name__ == '__main__':
    verify()
    print('ok: retained preparation, retrieval and publication hashes reconcile')
