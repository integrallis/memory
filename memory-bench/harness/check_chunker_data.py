#!/usr/bin/env python3
"""The real NLTK downloader/tokenizer work offline; corrupt pinned data fails closed."""

import shutil
import tempfile
from pathlib import Path
from unittest.mock import patch

import nltk

from chunker_data import PACKAGES, configure_nltk, default_cache


def main():
    source = default_cache() / "archives"
    with tempfile.TemporaryDirectory() as tmp:
        cache = Path(tmp)
        (cache / "archives").mkdir()
        for name in PACKAGES:
            shutil.copyfile(source / f"{name}.zip", cache / "archives" / f"{name}.zip")
        with patch("socket.socket.connect", side_effect=AssertionError("network forbidden")):
            configure_nltk(cache)
            assert nltk.sent_tokenize("Dr. Smith left. He returned at 5 p.m.") == [
                "Dr. Smith left.", "He returned at 5 p.m."]
            # The unchanged upstream chunker requests this legacy package on each call.
            assert nltk.download("punkt", quiet=True, raise_on_error=True)
            configure_nltk(cache)  # a warm cache remains offline
            archive = cache / "archives" / "punkt_tab.zip"
            data = bytearray(archive.read_bytes())
            data[len(data) // 2] ^= 1
            archive.write_bytes(data)
            try:
                configure_nltk(cache)
            except ValueError as exc:
                assert "SHA-256" in str(exc)
            else:
                raise AssertionError("corrupt archive was accepted")
    print("check_chunker_data: cold/warm real NLTK offline; corrupt archive rejected")


if __name__ == "__main__":
    main()
