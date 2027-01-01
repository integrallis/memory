"""Fetch the digest-pinned native MQuAKE file regenerate_attempt4.py reads; refuse changed bytes."""
import hashlib
import os
import tempfile
import urllib.request
from pathlib import Path

URL = ('https://raw.githubusercontent.com/princeton-nlp/MQuAKE/'
       'fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd/datasets/MQuAKE-CF-3k-v2.json')
SHA256 = 'f82091cbb668cef8f2537f79f1768af1840184450b347ff8c344336090ddc71e'


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def main():
    target = Path(os.environ['MEMORY_DATASETS']) / 'cache/trunk-write-latency/MQuAKE-CF-3k-v2.json'
    if target.exists():
        if digest(target) != SHA256:
            raise ValueError('cached dataset digest changed: ' + target.name)
    else:
        target.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(dir=target.parent, delete=False) as stream:
            temporary = Path(stream.name)
            try:
                with urllib.request.urlopen(URL, timeout=120) as source:
                    while block := source.read(1024 * 1024):
                        stream.write(block)
                stream.flush()
                if digest(temporary) != SHA256:
                    raise ValueError('download digest changed: ' + target.name)
                os.replace(temporary, target)
            finally:
                temporary.unlink(missing_ok=True)
    print('verified:', target.name, SHA256)


if __name__ == '__main__':
    main()
