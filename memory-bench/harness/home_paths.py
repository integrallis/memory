#!/usr/bin/env python3
"""Local home-directory paths in logs and committed text (#197).

A path such as `<home>/.modeljars/cache/...` names the operator's account. Harness output shows
paths relative to a named root instead, at the point it is written:

  <modeljars-cache>   $MODELJARS_CACHE, else ~/.modeljars/cache
  <datasets>          the memory-datasets directory beside the repository
  <research>          the memory-research directory beside the repository (reference clones)
  <repo>              this repository (the checkout or worktree the harness runs from)
  ~                   anything else under the home directory

`display(text)` applies those roots to a path or a line of text. `filter` does the same to stdin,
for runners that tee a command's output into a log (vps/runarm.sh).

`find(root)` lists every committed text line that still names a home directory: `/Users/<name>` or
`/home/<name>`, except the container image's own system user (`/home/memory`, see
memory-server/docker/Dockerfile). check_home_paths.py runs it in CI.

`scrub FILE...` is the one-off rewrite of existing logs: it replaces only the home prefix with `~`
and changes nothing else in the file.

    python3 home_paths.py find            # list offending lines, exit 1 if any
    python3 home_paths.py scrub FILE...   # rewrite home prefixes to ~ in place
    some-command | python3 home_paths.py filter
"""

import os
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent

# Accounts that are not a person's: the container image's system user, and macOS's shared folder.
ALLOWED_ACCOUNTS = frozenset({"memory", "Shared"})

# A home directory at the start of a path: not preceded by a word character, '.', '-' or another
# path segment, so `https://host/home/x` and `foo/Users/x` are not mistaken for one.
HOME_PATH = re.compile(r"(?<![\w.\-/])/(Users|home)/([A-Za-z0-9._-]+)")


def _is_person(match):
    return match.group(2) not in ALLOWED_ACCOUNTS


def scrub(text):
    """Replace each home-directory prefix with `~`; everything else is left byte-for-byte."""
    return HOME_PATH.sub(lambda m: "~" if _is_person(m) else m.group(0), text)


def scrub_values(value):
    """`scrub` applied to every string inside a results file's recorded config (lists and dicts
    included). Only the home prefix changes, so a recorded value that was not a home path still
    compares equal to the arm that asked for it (vps/summarize_replicates.py)."""
    if isinstance(value, str):
        return scrub(value)
    if isinstance(value, dict):
        return {k: scrub_values(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [scrub_values(v) for v in value]
    return value


def roots(env=None, home=None, repo=None):
    """(prefix, name) pairs, longest prefix first, so the most specific root wins."""
    env = os.environ if env is None else env
    home = str(Path(home if home is not None else Path.home()))
    repo = str(Path(repo if repo is not None else REPO))
    pairs = [
        (env.get("MODELJARS_CACHE") or os.path.join(home, ".modeljars", "cache"), "<modeljars-cache>"),
        (os.path.join(os.path.dirname(repo), "memory-datasets"), "<datasets>"),
        (os.path.join(os.path.dirname(repo), "memory-research"), "<research>"),
        (repo, "<repo>"),
        (home, "~"),
    ]
    return sorted(((p.rstrip("/"), n) for p, n in pairs if p and p != "/"), key=lambda pn: -len(pn[0]))


def display(text, env=None, home=None, repo=None):
    """A path or a line of text with each named root replaced, then any other home prefix."""
    return _apply(str(text), roots(env, home, repo))


def _apply(text, prefixes):
    for prefix, name in prefixes:
        text = re.sub(re.escape(prefix) + r"(?![\w.\-])", lambda _m, n=name: n, text)
    return scrub(text)


def find(root=None):
    """[(path, line number, line)] for every committed text line that names a home directory."""
    root = Path(root or REPO)
    out = subprocess.run(
        ["git", "grep", "-nIE", "/(Users|home)/[A-Za-z0-9._-]+"],
        cwd=root, capture_output=True, text=True, encoding="utf-8", errors="replace")
    if out.returncode not in (0, 1):
        raise SystemExit(f"git grep failed in {root}: {out.stderr.strip()}")
    hits = []
    for line in out.stdout.splitlines():
        path, number, text = line.split(":", 2)
        if any(_is_person(m) for m in HOME_PATH.finditer(text)):
            hits.append((path, int(number), text))
    return hits


def scrub_file(path):
    """Rewrite home prefixes in one file in place; True when it changed."""
    p = Path(path)
    data = p.read_bytes()
    text = data.decode("utf-8", errors="surrogateescape")
    new = scrub(text)
    if new == text:
        return False
    p.write_bytes(new.encode("utf-8", errors="surrogateescape"))
    return True


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__)
        return 0
    cmd, rest = argv[0], argv[1:]
    if cmd == "find":
        hits = find()
        for path, number, text in hits:
            print(f"{path}:{number}: {scrub(text)[:200]}")
        if hits:
            files = len({h[0] for h in hits})
            print(f"{len(hits)} line(s) in {files} file(s) name a local home directory "
                  f"(shown above with it replaced by ~). Write paths relative to a named root "
                  f"(memory-bench/harness/home_paths.py); for an existing log, "
                  f"`python3 memory-bench/harness/home_paths.py scrub <file>`.", file=sys.stderr)
            return 1
        return 0
    if cmd == "scrub":
        changed = [f for f in rest if scrub_file(f)]
        print(f"rewrote {len(changed)} of {len(rest)} file(s)")
        return 0
    if cmd == "filter":
        # Bytes in, bytes out: a line that is not UTF-8 passes through unchanged rather than
        # killing the filter, which would take the arm it is attached to down with it.
        prefixes = roots()
        for raw in sys.stdin.buffer:
            line = raw.decode("utf-8", errors="surrogateescape")
            sys.stdout.buffer.write(_apply(line, prefixes).encode("utf-8", errors="surrogateescape"))
            sys.stdout.buffer.flush()
        return 0
    print(f"unknown command {cmd!r}\n{__doc__}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
