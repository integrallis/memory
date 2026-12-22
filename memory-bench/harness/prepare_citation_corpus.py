#!/usr/bin/env python3
# /// script
# requires-python = ">=3.11"
# dependencies = ["pyarrow==21.0.0", "unidiff==0.7.5"]
# ///
"""Prepare the frozen #25 corpus; never imports or invokes a Memory validator."""
import argparse
import hashlib
import json
from pathlib import Path, PurePosixPath
import re
import subprocess
import urllib.parse
import urllib.request


REVISION = "c104f840cc67f8b6eec6f759ebc8b2693d585d4a"
PARQUET_HASH = "a45b1fe4e2f0c8390b2b2938ac83e92ed5979000856808f3679c07812e9e6dcd"
DATASET = "princeton-nlp/SWE-bench_Verified"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def safe_path(value):
    p = PurePosixPath(value)
    if p.is_absolute() or not p.parts or any(x in {"..", ".git"} for x in p.parts) or "\\" in value:
        raise ValueError(f"unsafe published path: {value!r}")
    return p


def candidate(row):
    from unidiff import PatchSet
    patches = PatchSet(row["patch"])
    for patch in sorted(patches, key=lambda p: p.path):
        if not patch.is_modified_file:
            continue
        path = safe_path(patch.path)
        # A symlink mode would not be a regular source file.
        if "120000" in str(patch.patch_info):
            continue
        for hunk in patch:
            for line in hunk:
                text = line.value.rstrip("\r\n")
                if line.is_removed and len("".join(text.split())) >= 16:
                    preimage = [l.value.rstrip("\r\n") for l in hunk if l.is_removed or l.is_context]
                    return patch, path, line.source_line_no, text, preimage, line.source_line_no - hunk.source_start
    return None


def patched_label(lines, number, text):
    if number > len(lines):
        return "UNRESOLVABLE"
    return "CONFIRMED" if text in lines[number - 1] else "REFUTED"


def source_location(source, preimage, offset):
    matches = [i for i in range(len(source) - len(preimage) + 1)
               if source[i:i + len(preimage)] == preimage]
    if len(matches) != 1:
        raise ValueError("published hunk has no unique exact source location")
    return matches[0] + offset + 1


def main():
    import pyarrow.parquet as parquet
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("parquet", type=Path)
    parser.add_argument("output", type=Path)
    parser.add_argument("--source-cache", type=Path, required=True)
    args = parser.parse_args()
    raw = args.parquet.read_bytes()
    if digest(raw) != PARQUET_HASH:
        raise ValueError("published parquet hash mismatch")
    root = args.output.resolve()
    if root.exists():
        raise ValueError("refusing to overwrite a prepared or incomplete corpus")
    root.mkdir(parents=True)
    cache = args.source_cache.resolve()
    cache.mkdir(parents=True, exist_ok=True)
    pin = cache / "dataset.sha256"
    if pin.exists() and pin.read_text().strip() != PARQUET_HASH:
        raise ValueError("source cache dataset pin mismatch")
    pin.write_text(PARQUET_HASH + "\n")
    rows = parquet.read_table(args.parquet).to_pylist()
    rows.sort(key=lambda row: digest(("memory25:" + row["instance_id"]).encode()))
    cases, selections, rejected = [], [], []
    for row in rows:
        selected = candidate(row)
        if selected is None:
            rejected.append({"instanceId": row["instance_id"], "reason": "no eligible modified-file line"})
            continue
        patch, relative, nominal, text, preimage, offset = selected
        iid, repo, base = row["instance_id"], row["repo"], row["base_commit"]
        if not re.fullmatch(r"[A-Za-z0-9_.-]+", iid) or not re.fullmatch(r"[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+", repo) or not re.fullmatch(r"[0-9a-f]{40}", base):
            raise ValueError("invalid published identity")
        url = f"https://raw.githubusercontent.com/{repo}/{base}/{urllib.parse.quote(str(relative))}"
        cached = cache / iid / relative
        hash_file = cached.with_name(cached.name + ".sha256")
        if cached.exists():
            source = cached.read_bytes()
            if not hash_file.exists() or hash_file.read_text().strip() != digest(source):
                raise ValueError("cached source hash mismatch")
        else:
            request = urllib.request.Request(url, headers={"User-Agent": "memory-citation-qualification/1"})
            with urllib.request.urlopen(request, timeout=60) as response:
                source = response.read()
            cached.parent.mkdir(parents=True, exist_ok=True)
            cached.write_bytes(source)
            hash_file.write_text(digest(source) + "\n")
        original_lines = source.decode("utf-8").splitlines()
        number = source_location(original_lines, preimage, offset)
        if number < 1 or number > len(original_lines) or original_lines[number - 1] != text:
            raise ValueError(f"published patch/source disagreement: {iid}:{relative}:{number}")
        original = root / "original" / iid / relative
        changed = root / "patched" / iid / relative
        for path in (original, changed):
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_bytes(source)
        patch_file = root / f"{iid}.patch"
        patch_file.write_text(str(patch), encoding="utf-8")
        for options in (["--check"], []):
            subprocess.run(["git", "-c", "core.autocrlf=false", "apply", *options, str(patch_file)],
                           cwd=root / "patched" / iid, check=True, capture_output=True)
        changed_bytes = changed.read_bytes()
        changed_lines = changed_bytes.decode("utf-8").splitlines()
        after_label = patched_label(changed_lines, number, text)
        selections.append({"instanceId": iid, "repository": repo, "baseCommit": base,
                           "path": str(relative), "nominalLine": nominal, "line": number, "sourceUrl": url,
                           "originalSha256": digest(source), "patchedSha256": digest(changed_bytes),
                           "patchSha256": digest(str(patch).encode()), "citationSha256": digest(text.encode()),
                           "patchedLabel": after_label})
        for arm, prefix, expected, hash_value in (
            ("original", "original", "CONFIRMED", digest(source)),
            ("patched", "patched", after_label, digest(changed_bytes)),
            ("unavailable", "unavailable", "UNRESOLVABLE", None),
        ):
            cases.append({"id": f"{iid}:{arm}", "arm": arm, "instanceId": iid,
                          "repository": repo, "baseCommit": base,
                          "path": str(PurePosixPath(prefix) / iid / relative),
                          "line": number, "text": text, "expected": expected,
                          "sourceSha256": hash_value})
        print(f"prepared {len(selections)}/30: {iid}", flush=True)
        if len(selections) == 30:
            break
    if len(selections) != 30:
        raise ValueError("fewer than 30 eligible published instances")
    dataset = {"repository": DATASET, "revision": REVISION,
               "path": "data/test-00000-of-00001.parquet", "sha256": PARQUET_HASH}
    corpus = {"schema": "memory-citation-corpus-v1", "dataset": dataset, "cases": cases}
    corpus_bytes = (json.dumps(corpus, indent=2, ensure_ascii=False) + "\n").encode()
    (root / "corpus.json").write_bytes(corpus_bytes)
    labels = []
    for case in cases:
        label = {k: v for k, v in case.items() if k != "text"}
        label["citationSha256"] = digest(case["text"].encode())
        labels.append(label)
    manifest = {"schema": "memory-citation-labels-v1", "dataset": dataset,
                "corpusSha256": digest(corpus_bytes), "selections": selections,
                "rejected": rejected, "cases": labels}
    (root / "labels.json").write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    print(f"prepared {len(cases)} cases; corpus sha256 {digest(corpus_bytes)}")


if __name__ == "__main__":
    main()
