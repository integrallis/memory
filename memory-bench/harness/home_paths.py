#!/usr/bin/env python3
"""Local home directories and account names in logs and committed text (#197).

A path such as `<home>/.modeljars/cache/...` names the operator's account, and so does the account
name in any other form. Harness output shows paths relative to a named root instead, at the point
it is written:

  <modeljars-cache>   $MODELJARS_CACHE, else ~/.modeljars/cache
  <datasets>          the memory-datasets directory beside the repository
  <research>          the memory-research directory beside the repository (reference clones)
  <repo>              this repository (the checkout or worktree the harness runs from)
  ~                   anything else under the home directory
  <user>              the account name itself, wherever else it appears

`display(text)` applies those to a path or a line of text. `filter` does the same to stdin, for
runners that tee a command's output into a log (vps/runarm.sh).

`find(root)` lists every committed text line that still names an account:

  - a home directory: `/Users/<name>` or `/home/<name>`
  - its flattened form, as in temporary-directory names: `-Users-<name>-...`, `-home-<name>-...`
  - Spring Boot's startup line: `... started by <name> in <dir>`
  - the bare name of a known account, anywhere
  - the coding tool's own directories, which carry a vendor name: a worktree it made (shown as
    `<worktree>/…`, the remainder repository-relative), the folder holding those (`<worktrees>`),
    and its session scratch space (`<scratch>`)

Service accounts are not people and are allowed: the container image's system user (`memory`, see
memory-server/docker/Dockerfile), `root`, CI's `runner`, `ubuntu` and macOS's `Shared`.

Known accounts are derived, never written into the repository: the names the three patterns above
capture, the account running the check ($USER, $LOGNAME, the home directory's name), and
home_paths_accounts.json, which holds only the SHA-256 of each lower-cased name (add one with
`add-account NAME`). check_home_paths.py runs `find` in CI.

`scrub FILE...` is the one-off rewrite of existing logs: it replaces only the home prefix with `~`
and a known account name with `<user>`, and changes nothing else in the file.

    python3 home_paths.py find                      # list offending lines, exit 1 if any
    python3 home_paths.py scrub [--account N] FILE...
    python3 home_paths.py add-account NAME          # record a name's hash, not the name
    some-command | python3 home_paths.py filter
"""

import hashlib
import json
import os
import re
import subprocess
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
ACCOUNTS_FILE = HERE / "home_paths_accounts.json"

# Accounts that are not a person's.
ALLOWED_ACCOUNTS = frozenset({"memory", "Shared", "root", "runner", "ubuntu"})
USER = "<user>"

# A home directory at the start of a path: not preceded by a word character, '.', '-' or another
# path segment, so `https://host/home/x` and `foo/Users/x` are not mistaken for one.
HOME_PATH = re.compile(r"(?<![\w.\-/])/(Users|home)/([A-Za-z0-9._-]+)")
# The same path flattened into one name, as tools do for per-directory temporary or state folders
# (`/private/tmp/work-1/-Users-<name>-Code-...`). Where the name ends cannot be told from the text,
# so anything but an allowed account or an already-scrubbed `<user>` is a hit.
FLAT_HOME = re.compile(r"(?<![\w\-])-(Users|home)-(<user>|[A-Za-z0-9._]+)")
# Spring Boot's startup line: `Starting X using Java N with PID N (<jar> started by <name> in <dir>)`.
# The trailing ` in <dir>` keeps prose such as "started by the" out.
STARTED_BY = re.compile(r"\bstarted by ([A-Za-z0-9._-]+) in [/~<]")
# Candidate words for the bare-name scan; a hyphenated name is matched as a run of parts.
WORD = re.compile(r"[A-Za-z0-9_]+(?:-[A-Za-z0-9_]+)*")

# The coding tool's own directories, which name a vendor (#197). The word is assembled so this
# file does not carry it. A checkout the tool made lives at `<anything>/.<tool>/worktrees/<name>`;
# its session scratch space at `/private/tmp/<tool>-<uid>/<slug>/<session-uuid>`.
TOOL = "cl" + "aude"
_PREFIX = r"(?:<[a-z-]+>|~)?(?:[^\s\"'`()\[\]<>]*/)?"
# a worktree root: the remainder after it is repository-relative. Directories beside the worktrees
# that are not checkouts (the memory-* data folders a stray `$repo/..` lookup creates) are kept.
TOOL_WORKTREE = re.compile(_PREFIX + r"\." + TOOL + r"/worktrees/(?!memory-)[A-Za-z0-9._-]+")
# the directory that holds the worktrees, when a path names it rather than a checkout inside it
TOOL_WORKTREES = re.compile(_PREFIX + r"\." + TOOL + r"/worktrees(?=/|`|\s|$)")
TOOL_SCRATCH = re.compile(
    r"(?:/private)?/tmp/" + TOOL + r"-\d+(?:/[^/\s\"'`]+/[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})?")
# anything else under one of the tool's dot-directories is still a hit for the scan
TOOL_DIR = re.compile(r"(?<![\w-])\." + TOOL + r"(?=/)")


def scrub_tool_paths(text):
    """The tool's worktree and scratch paths to `<worktree>`, `<worktrees>` and `<scratch>`."""
    text = TOOL_WORKTREE.sub("<worktree>", text)
    text = TOOL_WORKTREES.sub("<worktrees>", text)
    return TOOL_SCRATCH.sub("<scratch>", text)


def _is_person(name):
    return name not in ALLOWED_ACCOUNTS and name != USER


def name_hash(name):
    return hashlib.sha256(name.lower().encode("utf-8")).hexdigest()


def runtime_accounts(env=None, home=None):
    """The account running this process, if it is a person's: never committed, read at run time."""
    env = os.environ if env is None else env
    home = Path(home if home is not None else Path.home())
    names = {env.get("USER", ""), env.get("LOGNAME", ""), home.name}
    return {n for n in names if len(n) >= 3 and _is_person(n)}


def configured_hashes(path=ACCOUNTS_FILE):
    """{sha256: number of hyphen-separated parts} from home_paths_accounts.json."""
    try:
        data = json.loads(Path(path).read_text(encoding="utf-8"))
    except FileNotFoundError:
        return {}
    return {a["sha256"]: int(a["parts"]) for a in data.get("accounts", [])}


def _name_pattern(names):
    names = sorted({n for n in names if n}, key=len, reverse=True)
    if not names:
        return None
    return re.compile(r"(?<![A-Za-z0-9_])(" + "|".join(re.escape(n) for n in names) + r")(?![A-Za-z0-9_])",
                      re.IGNORECASE)


def scrub(text, names=()):
    """The tool's worktree and scratch paths to their placeholders, each home-directory prefix to
    `~`, then each named account to `<user>`; nothing else changes."""
    text = scrub_tool_paths(text)
    text = HOME_PATH.sub(lambda m: "~" if _is_person(m.group(2)) else m.group(0), text)
    pattern = _name_pattern(names)
    return pattern.sub(USER, text) if pattern else text


def scrub_values(value, names=None):
    """`scrub` applied to every string inside a results file's recorded config (lists and dicts
    included). Only home prefixes and account names change, so a recorded value that held neither
    still compares equal to the arm that asked for it (vps/summarize_replicates.py)."""
    names = runtime_accounts() if names is None else names
    if isinstance(value, str):
        return scrub(value, names)
    if isinstance(value, dict):
        return {k: scrub_values(v, names) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [scrub_values(v, names) for v in value]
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
    """A path or a line of text with each named root replaced, then any other home prefix, then
    the running account's name."""
    return _apply(str(text), roots(env, home, repo), runtime_accounts(env, home))


def _apply(text, prefixes, names):
    for prefix, name in prefixes:
        text = re.sub(re.escape(prefix) + r"(?![\w.\-])", lambda _m, n=name: n, text)
    return scrub(text, names)


def _tracked_text_files(root):
    out = subprocess.run(["git", "ls-files", "-z"], cwd=root, capture_output=True, check=True)
    for rel in out.stdout.decode("utf-8", errors="surrogateescape").split("\0"):
        if not rel:
            continue
        try:
            data = (Path(root) / rel).read_bytes()
        except (FileNotFoundError, IsADirectoryError):
            continue
        if b"\0" in data[:8192]:
            continue  # binary
        yield rel, data.decode("utf-8", errors="replace")


def _account_hits(text, hashes):
    """Known-account names in `text`, matched by hash over runs of hyphen-separated parts."""
    found = set()
    sizes = sorted(set(hashes.values()))
    for word in set(WORD.findall(text)):
        parts = word.split("-")
        for size in sizes:
            for i in range(len(parts) - size + 1):
                candidate = "-".join(parts[i:i + size])
                if hashes.get(name_hash(candidate)) == size:
                    found.add(candidate)
    return found


def find(root=None, accounts=None, hashes=None):
    """[(path, line number, reason, line)] for every committed text line that names an account.

    `accounts` adds plain names to look for (default: the running account); `hashes` replaces the
    configured {sha256: parts} map (default: home_paths_accounts.json)."""
    root = Path(root or REPO)
    known = dict(configured_hashes() if hashes is None else hashes)
    for name in (runtime_accounts() if accounts is None else accounts):
        known[name_hash(name)] = name.count("-") + 1
    files = list(_tracked_text_files(root))
    # first pass: the patterns, which also teach the bare-name scan the names they capture
    hits = []
    for rel, text in files:
        for number, line in enumerate(text.splitlines(), 1):
            reasons = []
            names = [m.group(2) for m in HOME_PATH.finditer(line) if _is_person(m.group(2))]
            if names:
                reasons.append("home directory")
            if any(_is_person(m.group(2)) for m in FLAT_HOME.finditer(line)):
                reasons.append("flattened home directory")
            started = [m.group(1) for m in STARTED_BY.finditer(line) if _is_person(m.group(1))]
            if started:
                reasons.append("started by")
            if TOOL_DIR.search(line) or TOOL_SCRATCH.search(line):
                reasons.append("tool directory")
            for name in names + started:
                known[name_hash(name)] = name.count("-") + 1
            if reasons:
                hits.append((rel, number, ", ".join(reasons), line))
    # second pass: the bare names of every known account
    flagged = {(h[0], h[1]) for h in hits}
    if known:
        for rel, text in files:
            if not _account_hits(text, known):
                continue
            for number, line in enumerate(text.splitlines(), 1):
                if (rel, number) not in flagged and _account_hits(line, known):
                    hits.append((rel, number, "account name", line))
    return sorted(hits)


def scrub_file(path, names=()):
    """Rewrite home prefixes and account names in one file in place; True when it changed."""
    p = Path(path)
    text = p.read_bytes().decode("utf-8", errors="surrogateescape")
    new = scrub(text, names)
    if new == text:
        return False
    p.write_bytes(new.encode("utf-8", errors="surrogateescape"))
    return True


def _redacted(line, names=()):
    """A hit as printed: what it would be after the scrub, so the report itself names no one."""
    line = FLAT_HOME.sub(lambda m: f"-{m.group(1)}-{USER}" if _is_person(m.group(2)) else m.group(0), line)
    line = STARTED_BY.sub(lambda m: f"started by {USER} in {m.group(0)[-1]}", line)
    return scrub(line, names)[:200]


def main(argv):
    if not argv or argv[0] in ("-h", "--help"):
        print(__doc__)
        return 0
    cmd, rest = argv[0], argv[1:]
    if cmd == "find":
        hits = find()
        for path, number, reason, text in hits:
            print(f"{path}:{number}: [{reason}] {_redacted(text, runtime_accounts())}")
        if hits:
            print(f"{len(hits)} line(s) in {len({h[0] for h in hits})} file(s) name an account. Write "
                  f"paths relative to a named root (home_paths.display); for an existing log, "
                  f"`python3 memory-bench/harness/home_paths.py scrub [--account NAME] <file>`.",
                  file=sys.stderr)
            return 1
        return 0
    if cmd == "scrub":
        names = set(runtime_accounts())
        files = []
        it = iter(rest)
        for arg in it:
            if arg == "--account":
                names.add(next(it))
            else:
                files.append(arg)
        changed = [f for f in files if scrub_file(f, names)]
        print(f"rewrote {len(changed)} of {len(files)} file(s)")
        return 0
    if cmd == "add-account":
        if len(rest) != 1 or not _is_person(rest[0]):
            print("usage: add-account NAME (a person's account, not a service account)", file=sys.stderr)
            return 2
        try:
            data = json.loads(ACCOUNTS_FILE.read_text(encoding="utf-8"))
        except FileNotFoundError:
            data = {"accounts": []}
        entry = {"sha256": name_hash(rest[0]), "parts": rest[0].count("-") + 1}
        if entry not in data["accounts"]:
            data["accounts"].append(entry)
            data["accounts"].sort(key=lambda a: a["sha256"])
        ACCOUNTS_FILE.write_text(json.dumps(data, indent=2) + "\n", encoding="utf-8")
        print(f"recorded {entry['sha256'][:12]}... ({entry['parts']} part(s)) in {ACCOUNTS_FILE.name}")
        return 0
    if cmd == "filter":
        # Bytes in, bytes out: a line that is not UTF-8 passes through unchanged rather than
        # killing the filter, which would take the arm it is attached to down with it.
        prefixes, names = roots(), runtime_accounts()
        for raw in sys.stdin.buffer:
            line = raw.decode("utf-8", errors="surrogateescape")
            sys.stdout.buffer.write(_apply(line, prefixes, names).encode("utf-8", errors="surrogateescape"))
            sys.stdout.buffer.flush()
        return 0
    print(f"unknown command {cmd!r}\n{__doc__}", file=sys.stderr)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
