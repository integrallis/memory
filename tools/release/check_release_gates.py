#!/usr/bin/env python3
"""Release gate check (#48): publishing must wait for the framework-compatibility matrix.

The matrix lives in one reusable workflow, .github/workflows/framework-compat.yml, called both by
CI (every push and pull request) and by release.yml. This check fails when release.yml can publish
without that matrix passing first, or when CI and release run different matrices, so a failing
framework line always blocks publish. Pure text checks: no YAML library, no network.
"""
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
WORKFLOWS = ROOT / ".github" / "workflows"
SHARED = "./.github/workflows/framework-compat.yml"


def jobs(text):
    """Top-level job names mapped to their bodies (indentation-based, two-space jobs)."""
    block = text.split("\njobs:\n", 1)
    if len(block) < 2:
        return {}
    out, name, lines = {}, None, []
    for line in block[1].splitlines():
        m = re.match(r"^  ([A-Za-z0-9_-]+):\s*$", line)
        if m:
            if name:
                out[name] = "\n".join(lines)
            name, lines = m.group(1), []
        elif name:
            lines.append(line)
    if name:
        out[name] = "\n".join(lines)
    return out


def check(release, ci, shared_exists):
    problems = []
    if not shared_exists:
        problems.append("framework-compat.yml is missing: the matrix has no single home")
    for label, text in (("release.yml", release), ("ci.yml", ci)):
        callers = [n for n, body in jobs(text).items() if f"uses: {SHARED}" in body]
        if not callers:
            problems.append(f"{label} does not call {SHARED}")
    rel = jobs(release)
    publish = rel.get("publish", "")
    callers = [n for n, body in rel.items() if f"uses: {SHARED}" in body]
    needs = re.search(r"^    needs:\s*(.+)$", publish, re.M)
    named = set(re.findall(r"[A-Za-z0-9_-]+", needs.group(1))) if needs else set()
    if not callers or not named.intersection(callers):
        problems.append("release.yml's publish job does not need the framework-compat job")
    return problems


def main():
    release = (WORKFLOWS / "release.yml").read_text()
    ci = (WORKFLOWS / "ci.yml").read_text()
    problems = check(release, ci, (WORKFLOWS / "framework-compat.yml").exists())
    if "--self-test" in sys.argv:
        bad = release.replace("needs:", "nope:")
        assert check(bad, ci, True), "a publish job that needs nothing must be refused"
    for p in problems:
        print("FAIL:", p)
    if problems:
        sys.exit(1)
    print("ok: publish waits for the framework-compat matrix CI also runs")


if __name__ == "__main__":
    main()
