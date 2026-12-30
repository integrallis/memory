"""Validate the retained measurement's provenance before regenerating its decision.

These hashes identify the completed, unchanged run; they are not adoption thresholds.
A new experiment needs a new record, not replacement of these measurements.
"""
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
RAW_SHA256 = 'e48f02a87536369c6b6ca6bced3599025cc631cac82f88d299993ca17f8d0690'
EXPECTED = {
    'sourceCommit': '574dadb59508f257b9d1516b3831a54fef7d7d3c',
    'inputSha256': '47a94084bf13e552323af84b1782968c7c1d150e22edf50c287bb9c47e19bea4',
    'boundedInputSha256': 'cd62c0071f20c2a7d8aa3d14fd121d417760e2061efe9e9632296d815e363e55',
    'model': 'org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1',
    'weightsSha256': 'b5ce9d77a3fc4b3b39ccb5643c36777911cc4eb46a66962eadfa3f5f60490d63',
    'dimension': 768, 'prefixes': 'none', 'workers': 1, 'touch': False,
    'timestamp': '2026-01-01T00:00:00Z', 'maxHeapBytes': 8 * 1024**3,
}
SETTINGS = {'semanticEnabled': True, 'lexicalEnabled': False, 'similarityFloor': -1.0,
            'semanticWeight': 1.0, 'recencyEnabled': False, 'diversityEnabled': False,
            'importanceWeight': 0.0, 'graphHops': 0, 'sourceChannel': False,
            'temporalWindow': False, 'entityBoost': False}


def require(condition, message):
    if not condition:
        raise ValueError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def verify_header(header, root):
    for key, value in EXPECTED.items():
        require(header.get(key) == value, 'changed measurement provenance: ' + key)
    for key, value in SETTINGS.items():
        require(header.get('settings', {}).get(key) == value, 'changed retrieval setting: ' + key)
    require(header['protocolSha256'] == digest(root / 'PROTOCOL.md'), 'protocol hash mismatch')
    require(header['artifactManifestSha256'] == digest(root / 'raw/artifact-manifest.json'),
            'artifact manifest hash mismatch')


def verify(root=HERE):
    raw = root / 'raw/observations.jsonl'
    require(digest(raw) == RAW_SHA256, 'retained raw stream changed')
    verify_header(json.loads(raw.read_text().splitlines()[0]), root)
    publication = json.loads((root / 'raw/publication.json').read_text())
    expected_logs = set()
    for log in publication['logs']:
        name = log['path']
        require(Path(name).name == name and name.endswith('.log'), 'invalid published log path')
        require(name not in expected_logs, 'duplicate published log')
        expected_logs.add(name)
        require(digest(root / 'raw' / name) == log['published_sha256'], 'published log changed: ' + name)
    require(expected_logs == {p.name for p in (root / 'raw').glob('*.log')}, 'unaccounted log')
    require(digest(root / 'raw/host.json') ==
            '23fc0bf0cf576103ec4923ab457e686d99578491930f94d536e4e85bfe73c3ca',
            'hardware record changed')


if __name__ == '__main__':
    verify()
    print('ok: unchanged observations, protocol, inputs, model, settings and publication logs')
