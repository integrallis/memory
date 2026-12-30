"""Fetch digest-pinned public inputs outside the repository; refuse changed cached bytes."""
import hashlib
import os
import tempfile
import urllib.request
from pathlib import Path

FILES = {
 'locomo10.json': ('https://raw.githubusercontent.com/snap-research/locomo/3eb6f2c585f5e1699204e3c3bdf7adc5c28cb376/data/locomo10.json','79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4'),
}


def digest(path):
    with path.open('rb') as stream: return hashlib.file_digest(stream,'sha256').hexdigest()


def fetch(url,expected,target):
    if target.exists():
        if digest(target)!=expected: raise ValueError('cached dataset digest changed: '+target.name)
        return
    target.parent.mkdir(parents=True,exist_ok=True)
    with tempfile.NamedTemporaryFile(dir=target.parent,delete=False) as stream:
        temporary=Path(stream.name)
        try:
            with urllib.request.urlopen(url,timeout=120) as source:
                while block:=source.read(1024*1024): stream.write(block)
            stream.flush()
            if digest(temporary)!=expected: raise ValueError('download digest changed: '+target.name)
            os.replace(temporary,target)
        finally:
            temporary.unlink(missing_ok=True)


if __name__=='__main__':
    root=Path(os.environ['MEMORY_DATASETS'])/'cache'
    for name,(url,expected) in FILES.items():
        fetch(url,expected,root/name)
        print('verified:',name,expected)
