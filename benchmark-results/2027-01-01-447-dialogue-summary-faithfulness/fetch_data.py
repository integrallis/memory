"""Fetch the two digest-pinned test splits select_items.py reads; refuse changed bytes."""
import hashlib
import os
import tempfile
import urllib.request
from pathlib import Path

FILES = {
    'samsum-test.csv': (
        'https://huggingface.co/datasets/knkarthick/samsum/resolve/'
        '6b929ff10edec703164e3ddb2e94aae058c9ab5f/test.csv',
        '0c1da58c77766d5eefaf89ee6c48133481df0730d706bcf826d01efd274d5e13',
    ),
    'dialogsum-test.csv': (
        'https://huggingface.co/datasets/knkarthick/dialogsum/resolve/'
        'a968e7aee0602e257935f1321a02e4287f7d5848/test.csv',
        'e76d1299c28cb1b21def1c9b2b2caee9ee385609d06b9f1dd800634db39c45a4',
    ),
}


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def main():
    root = Path(os.environ['MEMORY_DATASETS']) / 'cache/dialogue-summary-447'
    for name, (url, sha256) in FILES.items():
        target = root / name
        if target.exists():
            if digest(target) != sha256:
                raise ValueError('cached dataset digest changed: ' + name)
        else:
            root.mkdir(parents=True, exist_ok=True)
            with tempfile.NamedTemporaryFile(dir=root, delete=False) as stream:
                temporary = Path(stream.name)
                try:
                    with urllib.request.urlopen(url, timeout=120) as source:
                        while block := source.read(1024 * 1024):
                            stream.write(block)
                    stream.flush()
                    if digest(temporary) != sha256:
                        raise ValueError('download digest changed: ' + name)
                    os.replace(temporary, target)
                finally:
                    temporary.unlink(missing_ok=True)
        print('verified:', name, sha256)


if __name__ == '__main__':
    main()
