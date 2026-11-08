#!/usr/bin/env python3
"""No committed text names a local home directory (#197).

Self-checks home_paths.py's rewrite on synthetic lines, then scans every tracked text file in the
repository and fails on any `/Users/<name>` or `/home/<name>` path, the container image's system
user excepted. No server, no model, no network.

    python3 check_home_paths.py
"""

import os
import shutil
import subprocess
import sys
import tempfile

import home_paths as hp

# Built from parts so this file does not itself hold a home path.
MAC = "/" + "Users" + "/someone"
LINUX = "/" + "home" + "/someone"


def self_checks():
    # the one-off scrub rewrites only the home prefix
    line = f"INFO: Verifying cached model m (20.0 MiB) at {MAC}/.modeljars/cache/sha256/2e/model.gguf"
    assert hp.scrub(line) == "INFO: Verifying cached model m (20.0 MiB) at ~/.modeljars/cache/sha256/2e/model.gguf"
    assert hp.scrub(f"(file:{MAC}/.gradle/x.jar)") == "(file:~/.gradle/x.jar)"
    assert hp.scrub(f'"-Dx={LINUX}/data", "-Dy={MAC}"') == '"-Dx=~/data", "-Dy=~"'
    # not a home directory: the image's system user, a URL path, a nested segment, data text
    for keep in ("/" + "home/memory/.memory/token", "https://host/" + "home/someone/x", "a/" + "Users/b",
                 "Jean-Claude Juncker", "/" + "Users" + "/Shared/x"):
        assert hp.scrub(keep) == keep, keep

    # a results file's recorded config: strings scrubbed at any depth, other values untouched
    config = {"output_dir": f"{MAC}/r", "k": 10, "require": [f"data={LINUX}/d", "rerank=true"], "x": None}
    assert hp.scrub_values(config) == {"output_dir": "~/r", "k": 10, "require": ["data=~/d", "rerank=true"], "x": None}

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
    }
    for given, want in cases.items():
        got = hp.display(given, env=env, home=home, repo=repo)
        assert got == want, (given, got, want)
    env = {"MODELJARS_CACHE": "/var/cache/modeljars"}
    assert hp.display("/var/cache/modeljars/sha256/m", env=env, home=home, repo=repo) == "<modeljars-cache>/sha256/m"
    # a datasets path that does not sit under the repository's parent is shown relative to home
    assert hp.display(f"{MAC}/elsewhere/memory-datasets/c", env={}, home=home, repo=repo) == "~/elsewhere/memory-datasets/c"


def runarm_checks():
    """vps/runarm.sh writes the log through the filter, and still reports the command's status."""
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
        script = f"printf '%s\\n' 'at {MAC}/.modeljars/cache/m.gguf' 'from {LINUX}/x'; exit 3"
        done = subprocess.run(["bash", str(runarm), log, "bash", "-c", script], env=env, capture_output=True)
        assert done.returncode == 3, (done.returncode, done.stderr)
        text = open(log, "rb").read()
        assert b"at <modeljars-cache>/m.gguf" in text, text
        assert b"from ~/x" in text, text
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
    runarm_checks()
    hits = hp.find()
    for path, number, text in hits:
        print(f"{path}:{number}: {hp.scrub(text)[:200]}")
    if hits:
        print(f"FAIL: {len(hits)} committed line(s) in {len({h[0] for h in hits})} file(s) name a local "
              f"home directory (shown with it replaced by ~). Write paths relative to a named root "
              f"(home_paths.display); rewrite an existing log with `python3 home_paths.py scrub <file>`.")
        return 1
    print("ok: no committed text names a local home directory")
    return 0


if __name__ == "__main__":
    sys.exit(main())
