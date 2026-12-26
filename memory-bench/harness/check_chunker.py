#!/usr/bin/env python3
"""Self-check for the benchmark-chunker port in run_memory_bench.py (#80): the function body is the
clone's at the pinned commit (parity by source identity, since the clone is not executed here), and
on a fixture it packs whole sentences up to the token limit with one space between them and no
overlap, while the `window` chunker keeps its overlap.

    python3 check_chunker.py [--clone <MemoryAgentBench clone>]
"""

import argparse
import ast
import inspect
import os
import sys
from unittest.mock import patch

import run_memory_bench as rmb
from chunker_data import configure_nltk

DEFAULT_CLONE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..",
                             "memory-research", "reference_repos", "MemoryAgentBench")
PINNED = "5380260"


def body_lines(src):
    """Statement lines of a function body, whitespace-normalised, docstring and comments dropped."""
    tree = ast.parse(src)
    fn = next(n for n in ast.walk(tree) if isinstance(n, ast.FunctionDef) and n.name == "chunk_text_into_sentences")
    body = fn.body[1:] if isinstance(fn.body[0], ast.Expr) and isinstance(getattr(fn.body[0], "value", None), ast.Constant) else fn.body
    return [ast.unparse(stmt) for stmt in body]


def check():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--clone", default=DEFAULT_CLONE)
    args = ap.parse_args()
    configure_nltk()
    ours = body_lines(inspect.getsource(rmb.chunk_text_into_sentences))
    upstream_path = os.path.join(args.clone, "utils", "eval_other_utils.py")
    if os.path.exists(upstream_path):
        import subprocess
        commit = subprocess.run(["git", "-C", args.clone, "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
        assert commit.startswith(PINNED), f"clone at {commit}, the port was read at {PINNED}"
        theirs = body_lines(open(upstream_path, encoding="utf-8").read())
        assert ours == theirs, "the ported chunker differs from the clone's:\n" + "\n".join(
            f"  ours: {a!r}\n  theirs: {b!r}" for a, b in zip(ours, theirs) if a != b)
        parity = f"identical to the clone @ {commit}"
    else:
        parity = "clone absent; source parity not checked here"
    # fixture: short sentences, a tiny limit
    text = "The cat sat. The dog ran far away from the house. Birds sing. " * 3
    chunks = rmb.chunk_text_into_sentences(text, "gpt-4o-mini", chunk_size=12)
    enc = rmb.tokenizer
    assert all(len(enc.encode(c)) <= 12 or len(rmb.nltk.sent_tokenize(c)) == 1 for c in chunks), "a chunk exceeds the limit"
    assert all(c == c.strip() and "  " not in c for c in chunks), "sentences are joined by one space"
    assert " ".join(chunks).split() == text.split(), "chunks cover the text once, in order, with no overlap"
    assert len(chunks) >= 3
    window = rmb.chunks_for(text, "window", 12, 4)
    assert window != chunks, "the window chunker is a different chunker"
    # the window chunker overlaps consecutive chunks by `overlap` tokens; the benchmark chunker never does
    w0, w1 = enc.encode(window[0]), enc.encode(window[1])
    assert w0[-4:] == w1[:4], "window chunks overlap by the configured tokens"
    assert " ".join(chunks).split() == text.split(), "benchmark chunks never overlap"
    assert rmb.chunks_for(text, "benchmark", 12, 4) == chunks
    print(f"check_chunker: ok ({parity}; fixture {len(chunks)} sentence chunks vs {len(window)} window chunks)")
    return 0


def main():
    with patch("socket.socket.connect", side_effect=AssertionError("chunker check must be offline")):
        return check()


if __name__ == "__main__":
    sys.exit(main())
