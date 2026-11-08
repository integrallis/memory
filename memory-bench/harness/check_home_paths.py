#!/usr/bin/env python3
"""No committed text names a local account (#197).

Self-checks home_paths.py's rewrite and scan on synthetic lines and a scratch repository, then scans
every tracked text file in this repository and fails on a home directory (`/Users/<name>`,
`/home/<name>`), its flattened form (`-Users-<name>-`), Spring's `started by <name> in <dir>`, or
the bare name of a known account. Service accounts are allowed. No server, no model, no network.

    python3 check_home_paths.py
"""

import os
import re
import shutil
import subprocess
import sys
import tempfile

import home_paths as hp

# Built from parts so this file does not itself hold anything the scan rejects.
MAC = "/" + "Users" + "/someone"
LINUX = "/" + "home" + "/someone"
FLAT = "-" + "Users" + "-"
STARTED = "started" + " by "


def self_checks():
    # the one-off scrub rewrites only the home prefix
    line = f"INFO: Verifying cached model m (20.0 MiB) at {MAC}/.modeljars/cache/sha256/2e/model.gguf"
    assert hp.scrub(line) == "INFO: Verifying cached model m (20.0 MiB) at ~/.modeljars/cache/sha256/2e/model.gguf"
    assert hp.scrub(f"(file:{MAC}/.gradle/x.jar)") == "(file:~/.gradle/x.jar)"
    assert hp.scrub(f'"-Dx={LINUX}/data", "-Dy={MAC}"') == '"-Dx=~/data", "-Dy=~"'
    # not a home directory: the image's system user, a URL path, a nested segment, data text
    for keep in ("/" + "home/memory/.memory/token", "https://host/" + "home/someone/x", "a/" + "Users/b",
                 "Jean-" + hp.TOOL.capitalize() + " Juncker", "/" + "Users" + "/Shared/x"):
        assert hp.scrub(keep) == keep, keep

    # account names: the flattened form, Spring's line and bare text, whole words only, any case
    names = {"some-one"}
    assert hp.scrub(f"/private/tmp/work-7/{FLAT}some-one-Code-java/x", names) == f"/private/tmp/work-7/{FLAT}<user>-Code-java/x"
    assert hp.scrub(f"(x.jar {STARTED}some-one in ~/p)", names) == f"(x.jar {STARTED}<user> in ~/p)"
    assert hp.scrub("owner: Some-One.", names) == "owner: <user>."
    for keep in ("some-ones", "awesome-one", "some-one_x", "some"):
        assert hp.scrub(keep, names) == keep, keep
    # the running account is a person's only if it is not a service account
    assert hp.runtime_accounts({"USER": "some-one", "LOGNAME": "root"}, home="/root") == {"some-one"}
    assert hp.runtime_accounts({"USER": "runner"}, home="/" + "home/runner") == set()

    # a results file's recorded config: strings scrubbed at any depth, other values untouched
    config = {"output_dir": f"{MAC}/r", "k": 10, "require": [f"data={LINUX}/d", "rerank=true"], "x": None,
              "persistence": f"/tmp/w-1/{FLAT}some-one-Code/p"}
    assert hp.scrub_values(config, names={"some-one"}) == {
        "output_dir": "~/r", "k": 10, "require": ["data=~/d", "rerank=true"], "x": None,
        "persistence": f"/tmp/w-1/{FLAT}<user>-Code/p"}

    # point of logging: the most specific named root wins
    env = {}
    home, repo = MAC, MAC + "/Code/projects/memory-134"
    cases = {
        f"{MAC}/.modeljars/cache/sha256/2e/m.gguf": "<modeljars-cache>/sha256/2e/m.gguf",
        f"{MAC}/Code/projects/memory-datasets/cache/longmemeval-s.json": "<datasets>/cache/longmemeval-s.json",
        f"Per-query outcomes: {repo}/benchmark-results/x.csv (3 rows)": "Per-query outcomes: <repo>/benchmark-results/x.csv (3 rows)",
        f"{MAC}/Code/projects/memory-research/reference_repos/locomo": "<research>/reference_repos/locomo",
        f"{MAC}/Code/elsewhere/locomo": "~/Code/elsewhere/locomo",
        f"{repo}-other/x": "~/Code/projects/memory-134-other/x",
        f"{LINUX}/x": "~/x",
        f"s.jar {STARTED}someone in {repo})": f"s.jar {STARTED}<user> in <repo>)",
    }
    for given, want in cases.items():
        got = hp.display(given, env=env, home=home, repo=repo)
        assert got == want, (given, got, want)
    env = {"MODELJARS_CACHE": "/var/cache/modeljars"}
    assert hp.display("/var/cache/modeljars/sha256/m", env=env, home=home, repo=repo) == "<modeljars-cache>/sha256/m"
    # a datasets path that does not sit under the repository's parent is shown relative to home
    assert hp.display(f"{MAC}/elsewhere/memory-datasets/c", env={}, home=home, repo=repo) == "~/elsewhere/memory-datasets/c"


def tool_path_checks():
    """The coding tool's worktree and scratch paths become neutral placeholders; the vendor word is
    assembled from parts in home_paths.py and here, so neither file carries it."""
    dot = "." + hp.TOOL
    uuid = "7c13e3ee-69b1-4a17-9bc4-eb05afcb385c"
    cases = {
        f"Per-query outcomes: <projects>/memory/{dot}/worktrees/agent-a1b2c3/benchmark-results/x.tsv (3 rows)":
            "Per-query outcomes: <worktree>/benchmark-results/x.tsv (3 rows)",
        f"at {MAC}/Code/p/memory/{dot}/worktrees/fix-197/memory-bench/a.py":
            "at <worktree>/memory-bench/a.py",
        f"When the checkout is a worktree, `$repo/..` is `{dot}/worktrees/`.":
            "When the checkout is a worktree, `$repo/..` is `<worktrees>/`.",
        f"The stray `{dot}/worktrees/memory-datasets/cache/` comes from":
            "The stray `<worktrees>/memory-datasets/cache/` comes from",
        f"/private/tmp/{hp.TOOL}-501/{FLAT}x-Code/{uuid}/scratchpad/out.txt": "<scratch>/scratchpad/out.txt",
        f"/tmp/{hp.TOOL}-1000/run.log": "<scratch>/run.log",
    }
    for given, want in cases.items():
        got = hp.scrub(given)
        assert got == want, (given, got, want)
        assert hp.TOOL not in got.lower(), got
    # dataset text that happens to contain the word is data, not a path
    word = hp.TOOL.capitalize()
    for keep in (f"Jean-{word} Juncker", f"{word} Frollo", f"marie-{hp.TOOL}"):
        assert hp.scrub(keep) == keep, keep
    # point of logging: a sibling worktree's path from inside another checkout
    home, repo = MAC, MAC + "/Code/projects/memory"
    other = f"{repo}/{dot}/worktrees/agent-ff00/benchmark-results/y.tsv"
    assert hp.display(other, env={}, home=home, repo=repo) == "<worktree>/benchmark-results/y.tsv"

    # mutation: with the rules switched off, the cases above and the scan must fail. A self-test
    # that still passed would not be testing the rules.
    saved = (hp.TOOL_WORKTREE, hp.TOOL_WORKTREES, hp.TOOL_SCRATCH, hp.TOOL_DIR)
    never = re.compile(r"(?!x)x")
    try:
        hp.TOOL_WORKTREE = hp.TOOL_WORKTREES = hp.TOOL_SCRATCH = hp.TOOL_DIR = never
        survived = [g for g, w in cases.items() if hp.scrub(g) == w]
        assert not survived, ("cases pass without the rules", survived)
        with tempfile.TemporaryDirectory() as tmp:
            with open(os.path.join(tmp, "x.log"), "w") as f:
                f.write(next(iter(cases)) + "\n")
            subprocess.run(["git", "init", "-q", tmp], check=True)
            subprocess.run(["git", "-C", tmp, "add", "."], check=True)
            assert hp.find(tmp, accounts=set(), hashes={}) == [], "the scan finds nothing without the rules"
    finally:
        hp.TOOL_WORKTREE, hp.TOOL_WORKTREES, hp.TOOL_SCRATCH, hp.TOOL_DIR = saved


def find_checks():
    """The scan, on a scratch repository: every form is caught, names are learned from the patterns
    and from the hash list, and service accounts and prose are not hits."""
    with tempfile.TemporaryDirectory() as tmp:
        files = {
            "a.log": f"at {MAC}/.modeljars/x\n",                          # home path; teaches "someone"
            "b.json": f'"p": "/private/tmp/w-1/{FLAT}other-x-Code/y"\n',  # flattened
            "c.log": f"Starting S (s.jar {STARTED}third in ~/r)\n",       # Spring; teaches "third"
            "d.txt": "written by someone\nand by third\n",                # bare names learned above
            "e.txt": "hashed: Fourth-Person here\n",                      # bare, known only by hash
            "f.log": f"out: <projects>/m/.{hp.TOOL}/worktrees/agent-9f/x.tsv\n",  # tool worktree
            "g.log": f"wrote /private/tmp/{hp.TOOL}-501/s/u.txt\n",       # tool scratch
            "ok.txt": (f"{STARTED}root in /x\n{STARTED}the time\n-u 10001 --home-dir /" + "home/memory\n"
                       f"/tmp/w/{FLAT}<user>-Code\n" + "/" + "home/memory/.memory/token\n"
                       "someones awesome fourth-personal\n"),
        }
        for name, text in files.items():
            with open(os.path.join(tmp, name), "w") as f:
                f.write(text)
        subprocess.run(["git", "init", "-q", tmp], check=True)
        subprocess.run(["git", "-C", tmp, "add", "."], check=True)
        hits = hp.find(tmp, accounts=set(), hashes={hp.name_hash("fourth-person"): 2})
        got = sorted((h[0], h[1], h[2]) for h in hits)
        want = [("a.log", 1, "home directory"), ("b.json", 1, "flattened home directory"),
                ("c.log", 1, "started by"), ("d.txt", 1, "account name"), ("d.txt", 2, "account name"),
                ("e.txt", 1, "account name"), ("f.log", 1, "tool directory"), ("g.log", 1, "tool directory")]
        assert got == want, got
        # the report itself names no one it knows
        assert all("someone" not in hp._redacted(h[3], {"someone", "third"}) for h in hits)
        # the hash list holds hashes only, matched case-insensitively
        path = os.path.join(tmp, "accounts.json")
        with open(path, "w") as f:
            f.write('{"accounts": [{"sha256": "%s", "parts": 2}]}' % hp.name_hash("Fourth-Person"))
        assert hp.configured_hashes(path) == {hp.name_hash("fourth-person"): 2}


def runarm_checks():
    """vps/runarm.sh writes the log through the filter, keeps non-UTF-8 lines, still drops progress
    lines, and still reports the command's status."""
    runarm = hp.REPO / "memory-bench" / "vps" / "runarm.sh"
    with tempfile.TemporaryDirectory() as tmp:
        log = os.path.join(tmp, "arm.log")
        env = dict(os.environ, HOME=MAC)
        if not shutil.which("stdbuf"):
            # GNU coreutils' stdbuf is on the bench boxes and in CI; elsewhere, a pass-through
            # stand-in so the wrapper's own logic is still exercised
            shim = os.path.join(tmp, "stdbuf")
            with open(shim, "w") as f:
                f.write('#!/bin/sh\nwhile [ "${1#-}" != "$1" ]; do shift; done\nexec "$@"\n')
            os.chmod(shim, 0o755)
            env["PATH"] = tmp + os.pathsep + env.get("PATH", "")
        worktree_line = f"Per-query outcomes: /srv/p/.{hp.TOOL}/worktrees/agent-1a/r.tsv (1 rows)"
        script = (f"printf '%s\\n' 'at {MAC}/.modeljars/cache/m.gguf' 'from {LINUX}/x' 'run by someone' "
                  f"'{worktree_line}'; "
                  f"printf '\\377 10it/s, progress\\n\\377\\376 raw\\n'; exit 3")
        done = subprocess.run(["bash", str(runarm), log, "bash", "-c", script], env=env, capture_output=True)
        assert done.returncode == 3, (done.returncode, done.stderr)
        text = open(log, "rb").read()
        assert b"at <modeljars-cache>/m.gguf" in text, text
        assert b"from ~/x" in text, text
        assert b"run by <user>\n" in text, text
        assert b"Per-query outcomes: <worktree>/r.tsv (1 rows)\n" in text, text
        assert hp.TOOL.encode() not in text.lower(), text
        assert b"\xff\xfe raw\n" in text, ("a non-UTF-8 line reaches the log", text)
        output = [l for l in text.split(b"\n") if not l.startswith(b"===")]  # the banners echo the command
        assert not any(b"it/s" in l for l in output), ("progress lines are still dropped", text)
        assert b"FAILED rc=3" in text and MAC.encode() not in text and LINUX.encode() not in text, text


def filter_checks():
    """The filter itself, bytes in and bytes out: a line that is not UTF-8 passes through intact
    rather than killing the filter (and with it the arm it is attached to)."""
    given = f"a {MAC}/x\n".encode() + b"\xff\xfe raw\n" + f"b {LINUX}/y\n".encode()
    done = subprocess.run([sys.executable, str(hp.HERE / "home_paths.py"), "filter"], input=given,
                          env=dict(os.environ, HOME=MAC), capture_output=True)
    assert done.returncode == 0, done.stderr
    assert done.stdout == b"a ~/x\n\xff\xfe raw\nb ~/y\n", done.stdout


def main():
    self_checks()
    filter_checks()
    tool_path_checks()
    find_checks()
    runarm_checks()
    hits = hp.find()
    for path, number, reason, text in hits:
        print(f"{path}:{number}: [{reason}] {hp._redacted(text, hp.runtime_accounts())}")
    if hits:
        print(f"FAIL: {len(hits)} committed line(s) in {len({h[0] for h in hits})} file(s) name an account "
              f"(shown as they would be after the scrub). Write paths relative to a named root "
              f"(home_paths.display); rewrite an existing log with "
              f"`python3 home_paths.py scrub [--account NAME] <file>`.")
        return 1
    print("ok: no committed text names a local account")
    return 0


if __name__ == "__main__":
    sys.exit(main())
