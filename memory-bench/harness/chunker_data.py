#!/usr/bin/env python3
"""Provision pinned NLTK data, then use its real downloader against a local index.

Run `python memory-bench/harness/chunker_data.py --fetch` before the self-checks.
Only --fetch accesses the network. The upstream benchmark chunker stays unchanged.
"""

import argparse
import hashlib
import os
import tempfile
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET
import zipfile
from pathlib import Path

REVISION = "4f15a3d89eefe9748ec1c05be495d91289197155"
PACKAGES = {
    "punkt": (13905355, "51c3078994aeaf650bfc8e028be4fb42b4a0d177d41c012b6a983979653660ec"),
    "punkt_tab": (4319076, "e57f64187974277726a3417ca6f181ec5403676c717672eef6a748a7b20e0106"),
}


def default_cache():
    return Path(os.environ.get("MEMORY_NLTK_CACHE", Path(__file__).resolve().parents[2]
                               / "build" / "harness-nltk"))


def verified_archive(cache, name):
    path = cache / "archives" / f"{name}.zip"
    if not path.is_file():
        raise FileNotFoundError(f"Missing {path}; run chunker_data.py --fetch first")
    size, digest = PACKAGES[name]
    if path.stat().st_size != size:
        raise ValueError(f"Pinned NLTK {name} archive has the wrong size")
    data = path.read_bytes()
    if hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"Pinned NLTK {name} archive failed SHA-256 verification")
    return path, data


def fetch_archives(cache):
    """Explicit, bounded dependency provisioning; never runs during an offline check."""
    archives = cache / "archives"
    archives.mkdir(parents=True, exist_ok=True)
    for name, (size, digest) in PACKAGES.items():
        path = archives / f"{name}.zip"
        if path.exists():
            verified_archive(cache, name)
            continue
        url = f"https://raw.githubusercontent.com/nltk/nltk_data/{REVISION}/packages/tokenizers/{name}.zip"
        for attempt in range(1, 4):
            try:
                with urllib.request.urlopen(url, timeout=30) as response:
                    data = response.read(size + 1)
                break
            except (OSError, urllib.error.URLError):
                if attempt == 3:
                    raise
                print(f"NLTK {name}: provisioning attempt {attempt} failed; retrying", flush=True)
                time.sleep(attempt)
        if len(data) != size or hashlib.sha256(data).hexdigest() != digest:
            raise ValueError(f"Downloaded NLTK {name} failed size/SHA-256 verification")
        with tempfile.NamedTemporaryFile(dir=archives, delete=False) as tmp:
            temporary = Path(tmp.name)
            tmp.write(data)
        try:
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def configure_nltk(cache=None):
    """Configure this self-check process with real NLTK, using only verified local data."""
    import nltk

    cache = (default_cache() if cache is None else Path(cache)).resolve()
    index = ET.Element("nltk_data")
    packages = ET.SubElement(index, "packages")
    for name in PACKAGES:
        path, data = verified_archive(cache, name)
        with zipfile.ZipFile(path) as archive:
            unzipped_size = sum(member.file_size for member in archive.infolist())
        ET.SubElement(packages, "package", id=name, url=path.as_uri(), subdir="tokenizers",
                      size=str(len(data)), unzipped_size=str(unzipped_size), unzip="1",
                      checksum=hashlib.md5(data).hexdigest(),
                      sha256_checksum=PACKAGES[name][1])
    index_path = cache / "index.xml"
    ET.ElementTree(index).write(index_path, encoding="utf-8", xml_declaration=True)
    # Keep the local index and archives inside the explicitly authorized NLTK data directory.
    downloader = nltk.downloader.Downloader(server_index_url=index_path.as_uri(),
                                            download_dir=str(cache))
    if str(cache) not in nltk.data.path:
        nltk.data.path.insert(0, str(cache))
    downloader.download(list(PACKAGES), quiet=True, raise_on_error=True)
    # This is the real downloader, not a tokenizer/download stub. Subsequent legacy `punkt`
    # requests in the verbatim benchmark function resolve against the same local index.
    nltk.download = downloader.download


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--fetch", action="store_true")
    args = parser.parse_args()
    cache = default_cache()
    if args.fetch:
        fetch_archives(cache)
    configure_nltk(cache)
    print(f"NLTK punkt data verified at nltk_data@{REVISION}")


if __name__ == "__main__":
    main()
