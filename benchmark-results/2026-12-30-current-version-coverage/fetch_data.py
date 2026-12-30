"""Fetch digest-pinned public inputs outside the repository; refuse changed cached bytes."""
import hashlib
import os
import tempfile
import urllib.request
from pathlib import Path

FILES = {
 'counterfact.json': ('https://rome.baulab.info/data/dsets/counterfact.json','d017056125178a13728594e66a801357a8db9ed7973a7425554bb4271de9fc6f'),
 'MQuAKE-T.json': ('https://raw.githubusercontent.com/princeton-nlp/MQuAKE/fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd/datasets/MQuAKE-T.json','58500a1d4aaf9e036c23a1d9dd6be2d73d693e35a695614842f211ea5aff59f2'),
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
    root=Path(os.environ['MEMORY_DATASETS'])/'cache/current-version-qualification'
    for name,(url,expected) in FILES.items():
        fetch(url,expected,root/name)
        print('verified:',name,expected)
