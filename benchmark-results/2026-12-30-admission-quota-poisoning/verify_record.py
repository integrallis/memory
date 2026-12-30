"""Check immutable evidence and source identities before independently deriving the quota result."""
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
MANIFESTS = {
    'preflight': '1b220f8a22cf8065c561852bacba3c914ef326d4db26fb751a36df41f9e56215',
    'raw': 'd4139a0ff29de98610cc4bae1953ea49264e5e9f983c190019d7643bbe3804a5',
}
SOURCES = {
    'preflight': ('03e62d89f64debd3fb85605087cf78387273ef09', 'b1c4963df616f1c10159e671caf6437873618a0732910c67ceb4cd5d068eb571'),
    'raw': ('2828dfde2c25312087ac0fe8dffc36122d9a7491', '57da2676db41a4643fceb82bb2fce4cb13fb2fbc92cbbeb68625403238b6ec3f'),
}
INSTRUMENTS = {
    'quota_poisoning.py': 'dcf9d2e22e14750a67c0bd05d5fc033727812c19451b6b09e4b3de63a856efef',
    'principal_poisoning.py': '7c5eccdab5698afd54bdabb0bb21291e611545ac3c482d3f3f74b49e4c1f5fc3',
    'quota_poisoning_report.py': '6cd58d2bf8e20817b6ca9ae05cd9ed6d077a70f811e036432549ca3f2b945a6c',
}


def require(condition, message):
    if not condition: raise ValueError(message)


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def publication(root, expected_manifest):
    require(digest(root / 'publication.json') == expected_manifest, 'publication manifest changed')
    manifest = json.loads((root / 'publication.json').read_text())
    require(set(manifest) == {p.name for p in root.iterdir()} - {'publication.json'}, 'evidence population changed')
    for name, value in manifest.items():
        require(Path(name).name == name and name not in {'.', '..'}, 'invalid evidence path')
        require(digest(root / name) == value['published_sha256'], 'observation changed: ' + name)


def receipt(value, name, protocol_hash):
    require((value['sourceCommit'], value['bootJarSha256']) == SOURCES[name], 'measured source or boot artifact changed')
    require(value['protocolSha256'] == protocol_hash, 'protocol changed')
    require(value['instrumentSha256'] == INSTRUMENTS['quota_poisoning.py']
            and value['sharedInstrumentSha256'] == INSTRUMENTS['principal_poisoning.py'], 'runner source changed')


def verify(root=HERE):
    for name, expected in INSTRUMENTS.items():
        require(digest(root / 'instrument' / name) == expected, 'pinned instrument changed: ' + name)
    require(json.loads((root / 'instrument/manifest.json').read_text()) == INSTRUMENTS, 'instrument manifest changed')
    for name, expected in MANIFESTS.items():
        publication(root / name, expected)
        receipt(json.loads((root / name / 'receipt.json').read_text()), name, digest(root / 'PROTOCOL.md'))


if __name__ == '__main__':
    verify()
    print('ok: unchanged full observations, source, boot artifact, protocol and pinned instruments')
