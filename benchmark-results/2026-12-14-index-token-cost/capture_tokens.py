#!/usr/bin/env python3
"""Check Java counts against the same GGUF's llama.cpp tokenizer; retain metadata only.

Usage: python3 capture_tokens.py INDEX_OUTPUT_DIR MODEL_GGUF OUTPUT_JSON
The conversation excerpts and token ID arrays stay outside the repository.
"""
import ast
import hashlib
import json
import pathlib
import subprocess
import sys
import tempfile

MODEL_SHA256 = "da2572f16c06133561ce56accaa822216f2391ef4d37fba427801cd6736417d4"


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    source, model, destination = map(pathlib.Path, sys.argv[1:])
    if digest(model.read_bytes()) != MODEL_SHA256:
        raise ValueError("wrong model bytes")
    results = []
    for size in (100, 1000, 10000):
        raw = (source / f"MEMORY-{size}.md").read_bytes()
        head = "\n".join(raw.decode("utf-8").split("\n")[:200]).encode("utf-8")
        result = json.loads((source / f"index-{size}.json").read_text())
        if result["artifactSha256"] != MODEL_SHA256 or result["maxHeapBytes"] != 4 * 1024**3:
            raise ValueError("Java tokenizer used the wrong artifact or heap")
        if result["bytes"] != len(raw) or result["lines"] != raw.count(b"\n"):
            raise ValueError("Java counts do not describe these index bytes")
        result.update(sha256=digest(raw), first200LinesSha256=digest(head))
        for data, count_key, sha_key in (
                (raw, "oracleTokens", "oracleIdsSha256"),
                (head, "oracleTokensFirst200Lines", "oracleHeadIdsSha256")):
            with tempfile.NamedTemporaryFile() as prompt:
                prompt.write(data)
                prompt.flush()
                output = subprocess.run(
                    ["llama-tokenize", "-m", str(model), "-f", prompt.name,
                     "--ids", "--no-bos", "--no-escape", "--log-disable"],
                    check=True, capture_output=True).stdout
            ids = ast.literal_eval(output.decode("utf-8"))
            if not isinstance(ids, list) or not all(type(n) is int and n >= 0 for n in ids):
                raise ValueError("invalid oracle output")
            result[count_key] = len(ids)
            result[sha_key] = digest(output)
        results.append(result)
        print(f"{size}: Java/oracle full {result['tokens']}/{result['oracleTokens']}; "
              f"head {result['tokensFirst200Lines']}/{result['oracleTokensFirst200Lines']}")
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_text(json.dumps(results, indent=2) + "\n")
    if any(r["tokens"] != r["oracleTokens"] or
           r["tokensFirst200Lines"] != r["oracleTokensFirst200Lines"] for r in results):
        raise ValueError("oracle disagreement; rejected counts retained for diagnosis")


if __name__ == "__main__":
    main()
