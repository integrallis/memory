#!/usr/bin/env python3
"""Compare two memory-bench embedding caches vector by vector.

The cache format is memory-bench's EmbeddingCache (FORMAT 1): a sequence of records, each a
`DataOutputStream.writeUTF` key (the digest of the exact text), an `int` vector length and that many
big-endian `float`s. Keys are text digests, so two caches of the same corpus under two library
versions can be joined without the texts.

    python3 compare-vectors.py <old.vec> <new.vec> [<new2.vec> ...]

Prints, over the keys present in both: how many vectors are bit-identical, the distribution of
cosine similarity and of the largest absolute per-component difference, and the norm statistics.
Nothing is sampled; every shared key is compared.
"""
import math
import struct
import sys
from pathlib import Path


def read_cache(path):
    vectors = {}
    data = Path(path).read_bytes()
    pos, n = 0, len(data)
    while pos < n:
        if pos + 2 > n:
            break
        (klen,) = struct.unpack_from(">H", data, pos)
        pos += 2
        if pos + klen + 4 > n:
            break
        key = data[pos : pos + klen].decode("utf-8", errors="strict")  # digests are ASCII
        pos += klen
        (dim,) = struct.unpack_from(">i", data, pos)
        pos += 4
        if pos + 4 * dim > n:
            break  # truncated tail, as the Java reader treats it
        vec = struct.unpack_from(f">{dim}f", data, pos)
        pos += 4 * dim
        vectors[key] = vec
    return vectors


def cosine(a, b):
    dot = sum(x * y for x, y in zip(a, b))
    na = math.sqrt(sum(x * x for x in a))
    nb = math.sqrt(sum(y * y for y in b))
    return dot / (na * nb) if na and nb else float("nan")


def percentiles(values, ps=(0, 1, 5, 50, 95, 99, 100)):
    if not values:
        return {}
    s = sorted(values)
    out = {}
    for p in ps:
        i = min(len(s) - 1, max(0, round(p / 100 * (len(s) - 1))))
        out[p] = s[i]
    return out


def main():
    if len(sys.argv) < 3:
        raise SystemExit(__doc__)
    old = read_cache(sys.argv[1])
    new = {}
    for p in sys.argv[2:]:
        new.update(read_cache(p))
    shared = [k for k in new if k in old]
    print(f"old cache: {len(old)} vectors  new cache(s): {len(new)} vectors  shared keys: {len(shared)}")
    if not shared:
        return
    dims = {len(old[k]) for k in shared} | {len(new[k]) for k in shared}
    print(f"dimensions seen: {sorted(dims)}")
    identical = 0
    cosines, maxdiffs, old_norms, new_norms = [], [], [], []
    for k in shared:
        a, b = old[k], new[k]
        if a == b:
            identical += 1
        cosines.append(cosine(a, b))
        maxdiffs.append(max(abs(x - y) for x, y in zip(a, b)))
        old_norms.append(math.sqrt(sum(x * x for x in a)))
        new_norms.append(math.sqrt(sum(y * y for y in b)))
    print(f"bit-identical: {identical} of {len(shared)} ({100.0 * identical / len(shared):.2f}%)")
    print("cosine(old, new) percentiles:", {p: round(v, 6) for p, v in percentiles(cosines).items()})
    print("max |old-new| per vector, percentiles:", {p: f"{v:.3e}" for p, v in percentiles(maxdiffs).items()})
    print("old norm percentiles:", {p: round(v, 4) for p, v in percentiles(old_norms).items()})
    print("new norm percentiles:", {p: round(v, 4) for p, v in percentiles(new_norms).items()})
    below = sum(1 for c in cosines if c < 0.999)
    print(f"vectors with cosine < 0.999: {below} ({100.0 * below / len(shared):.3f}%)")


if __name__ == "__main__":
    main()
