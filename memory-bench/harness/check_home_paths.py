#!/usr/bin/env python3
"""No committed text names a local home directory (#197).

Self-checks home_paths.py's rewrite on synthetic lines, then scans every tracked text file in the
repository and fails on any `/Users/<name>` or `/home/<name>` path, the container image's system
user excepted. No server, no model, no network.

    python3 check_home_paths.py
"""

import sys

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


def main():
    self_checks()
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
