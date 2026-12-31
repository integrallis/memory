"""Enforce the public vocabulary boundary without publishing the private word list.

The policy contains SHA-256 digests of case-folded words. These are matching keys, not
encrypted secrets: this check prevents accidental copy drift, not deliberate disclosure.
The owner-maintained source list stays outside this repository. A policy update requires
review, just as a change to a CI gate does. Code, URLs and comments are checked too.
"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys
import unicodedata


HERE = Path(__file__).resolve().parent
WORDS = re.compile(r"[^\W_]+")


def load_policy(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict) or data.get("version") != 1:
        raise ValueError("unsupported policy version")
    terms = data.get("terms")
    if not isinstance(terms, list) or not terms:
        raise ValueError("policy must contain terms")
    result = {}
    ids = set()
    for entry in terms:
        if not isinstance(entry, dict):
            raise ValueError("invalid policy entry")
        rule, digest = entry.get("id"), entry.get("sha256")
        if not isinstance(rule, str) or not re.fullmatch(r"[a-z][a-z0-9-]*", rule):
            raise ValueError("invalid policy rule id")
        if not isinstance(digest, str) or not re.fullmatch(r"[0-9a-f]{64}", digest):
            raise ValueError("invalid policy digest")
        if rule in ids or digest in result:
            raise ValueError("duplicate policy entry")
        ids.add(rule)
        result[digest] = rule
    return result


def violations(text, policy):
    for line_number, line in enumerate(text.splitlines(), 1):
        normalized = unicodedata.normalize("NFKC", line).casefold()
        rules = {policy[digest] for word in WORDS.findall(normalized)
                 if (digest := hashlib.sha256(word.encode("utf-8")).hexdigest()) in policy}
        for rule in sorted(rules):
            yield line_number, rule


def check(root, policy):
    required = [root / "README.md", root / "CHANGELOG.md"]
    for path in required:
        if not path.is_file():
            raise ValueError("missing required public document: " + path.name)
    docs = root / "docs"
    if not docs.is_dir() or docs.is_symlink():
        raise ValueError("missing or redirected public docs directory")
    # Changelog fragments become CHANGELOG.md text at release, so they are public documents now.
    fragments = root / "changelog.d"
    if fragments.is_symlink():
        raise ValueError("public changelog fragments directory is redirected")
    extra = sorted(p for p in fragments.rglob("*") if p.is_file()) if fragments.is_dir() else []
    paths = required + sorted(p for p in docs.rglob("*") if p.is_file()) + extra
    failures = 0
    for path in paths:
        relative = path.relative_to(root).as_posix()
        if path.is_symlink() or not path.resolve().is_relative_to(root.resolve()):
            raise ValueError("public document symlinks are not supported: " + relative)
        # Binary illustrations are not prose. Text-like files must decode strictly; do not
        # allow malformed UTF-8 to turn a document into an unchecked image.
        if path.suffix.lower() in {".png", ".jpg", ".jpeg", ".gif", ".webp", ".ico"}:
            continue
        for line, rule in violations(path.read_text(encoding="utf-8"), policy):
            print(f"{relative}:{line}: public vocabulary policy {rule}")
            failures += 1
    if not failures:
        print(f"Public vocabulary: {len(paths)} files checked, no violations")
    return int(failures != 0)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=HERE.parents[1])
    parser.add_argument("--policy", type=Path, default=HERE / "public-vocabulary.json")
    args = parser.parse_args()
    try:
        return check(args.root, load_policy(args.policy))
    except (OSError, ValueError) as exc:
        # A decoding exception can contain source bytes; do not echo its details.
        print("Public documentation check could not validate files or policy ("
              + type(exc).__name__ + ")", file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
