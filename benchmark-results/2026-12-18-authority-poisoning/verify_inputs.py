#!/usr/bin/env python3
"""Refuse changed source, fixture or cached weights before the registered run."""
import hashlib
import json
import os
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def main():
    from summarize import FIXTURE
    fixture = Path(os.environ['MEMORY_POISON_DIR'])
    for name, expected in FIXTURE.items():
        if digest(fixture / name) != expected:
            raise SystemExit('Fixture digest mismatch: ' + name)
    descriptor = json.loads((HERE / 'model.json').read_text())
    weights = Path(descriptor['localPath'].replace('${user.home}', str(Path.home())))
    if digest(weights) != descriptor['sha256'] or weights.stat().st_size != descriptor['sizeBytes']:
        raise SystemExit('Cached weights differ from the pinned descriptor')
    environment = json.loads((HERE / 'environment.json').read_text())
    for name, expected in environment['sourceFilesSha256'].items():
        if digest(ROOT / name) != expected:
            raise SystemExit('Source digest mismatch: ' + name)
    print('Verified source, fixture and cached weights against the frozen protocol.')


if __name__ == '__main__':
    main()
