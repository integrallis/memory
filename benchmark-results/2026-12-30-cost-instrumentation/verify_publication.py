"""Verify published evidence bytes, runtime manifests and the pinned postprocessor."""
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def main():
    raw = HERE / 'raw'
    manifest = json.loads((raw / 'publication-manifest.json').read_text())
    listed = set()
    for entry in manifest['files']:
        path = raw / entry['path']
        if entry['path'] in listed or not path.resolve().is_relative_to(raw.resolve()):
            raise ValueError('duplicate or invalid publication path')
        listed.add(entry['path'])
        if digest(path) != entry['published_sha256'] or path.stat().st_size != entry['published_bytes']:
            raise ValueError('published bytes changed: ' + entry['path'])
    actual = {str(p.relative_to(raw)) for p in raw.rglob('*') if p.is_file()
              and p.name != 'publication-manifest.json'}
    if actual != listed:
        raise ValueError('unlisted or missing raw evidence')
    for metadata in raw.glob('attempt-*/metadata.json'):
        data = json.loads(metadata.read_text())
        if data['runtime_sha256'] != digest(metadata.parent / 'runtime.json'):
            raise ValueError('runtime manifest differs from recorded bytes')
    provenance = json.loads((HERE / 'postprocessing-provenance.json').read_text())
    if digest(HERE / 'cost_columns.py') != provenance['source_sha256']:
        raise ValueError('pinned postprocessor changed')


if __name__ == '__main__':
    main()
