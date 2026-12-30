"""Fetch pinned public LoCoMo and LongMemEval author-cache inputs, never replace bad caches."""
import hashlib
import os
from pathlib import Path
import tarfile
import tempfile
from urllib.request import urlopen

LOCOMO = ('https://raw.githubusercontent.com/snap-research/locomo/main/data/locomo10.json',
          '79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4')
ARCHIVE = ('https://drive.usercontent.google.com/download?id=1Y6vImnr_WQZXv4bKzpqPdHMbyoat8b_P&export=download&confirm=t',
           '2c87f279962968e86ff5a1b64be8c83c2c21077e0cf5fc76fb9c84db1d8ce7c1')
MEMBER = 'merged_cache_session-summ_llama-3.1-8b-instruct_zeroshot.json'
MEMBER_SHA = 'ad40d77030d13dec2e76fb6e7d0c1c533822e13d20c13bcd34499b1f13ac789d'


def verify(path, digest):
    with path.open('rb') as stream:
        if hashlib.file_digest(stream, 'sha256').hexdigest() != digest:
            raise ValueError('digest mismatch; existing file retained: ' + str(path))


def fetch(path, url, digest, maximum):
    if path.exists():
        verify(path, digest)
        return
    path.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(dir=path.parent) as tmp:
        staged = Path(tmp) / 'download'
        with urlopen(url, timeout=120) as response, staged.open('wb') as output:
            total = 0
            while chunk := response.read(1024 * 1024):
                total += len(chunk)
                if total > maximum:
                    raise ValueError('download exceeds declared bound')
                output.write(chunk)
        verify(staged, digest)
        # No overwriting a concurrently created or incorrect cache entry.
        try:
            os.link(staged, path)
        except FileExistsError:
            verify(path, digest)


def extract(archive, target, member, digest, size):
    if target.exists():
        verify(target, digest)
        return
    target.parent.mkdir(parents=True, exist_ok=True)
    with tarfile.open(archive, 'r:gz') as tar:
        entries = [entry for entry in tar.getmembers() if entry.name == member]
        if len(entries) != 1 or not entries[0].isreg() or entries[0].size != size:
            raise ValueError('expected one bounded regular archive member')
        with tar.extractfile(entries[0]) as stream:
            raw = stream.read(size + 1)
    if len(raw) != size or hashlib.sha256(raw).hexdigest() != digest:
        raise ValueError('archive member digest/size mismatch')
    with tempfile.TemporaryDirectory(dir=target.parent) as tmp:
        staged = Path(tmp) / 'member'
        staged.write_bytes(raw)
        try:
            os.link(staged, target)
        except FileExistsError:
            verify(target, digest)


def main():
    root = Path(os.environ['MEMORY_DATASETS']) / 'cache'
    fetch(root / 'locomo10.json', *LOCOMO, 4_000_000)
    folder = root / 'longmemeval-index-expansion'
    target = folder / MEMBER
    if target.exists():
        verify(target, MEMBER_SHA)
    else:
        archive = folder / 'index_expansion_results.tar.gz'
        fetch(archive, *ARCHIVE, 70_000_000)
        extract(archive, target, MEMBER, MEMBER_SHA, 34_550_918)


if __name__ == '__main__':
    main()
