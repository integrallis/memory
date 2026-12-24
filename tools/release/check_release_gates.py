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


def strip_comments(text):
    """Drops YAML comments (a # at line start or after whitespace) and normalises line endings."""
    out = []
    for line in text.replace("\r\n", "\n").splitlines():
        out.append(re.sub(r"(^|\s)#.*$", "", line).rstrip())
    return "\n".join(out)


def jobs(text):
    """Top-level job names mapped to their bodies (indentation-based, two-space jobs)."""
    block = strip_comments(text).split("\njobs:\n", 1)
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


def needs_of(body):
    """The job names a job body's needs: names, as a scalar, a flow list or a block list."""
    lines = body.splitlines()
    for i, line in enumerate(lines):
        m = re.match(r"^    needs:\s*(.*)$", line)
        if not m:
            continue
        if m.group(1):
            return set(re.findall(r"[A-Za-z0-9_-]+", m.group(1)))
        named = set()
        for item in lines[i + 1:]:
            im = re.match(r"^\s+-\s*([A-Za-z0-9_-]+)\s*$", item)
            if not im:
                break
            named.add(im.group(1))
        return named
    return set()


def publishes(body):
    """Gradle publishing or JReleaser deployment must both wait for compatibility checks."""
    return (re.search(r"gradlew\b[^\n]*\bpublish", body) is not None
            or ("jreleaser/release-action@" in body
                and re.search(r"arguments:\s*deploy\b", body) is not None))


def check(release, ci, shared_exists):
    problems = []
    if not shared_exists:
        problems.append("framework-compat.yml is missing: the matrix has no single home")
    for label, text in (("release.yml", release), ("ci.yml", ci)):
        if not [n for n, body in jobs(text).items() if f"uses: {SHARED}" in body]:
            problems.append(f"{label} does not call {SHARED}")
    rel = jobs(release)
    callers = {n for n, body in rel.items() if f"uses: {SHARED}" in body}
    publishers = {n: body for n, body in rel.items() if publishes(body)}
    if not publishers:
        problems.append("release.yml has no job that runs a Gradle publish (the check would be vacuous)")
    for name, body in publishers.items():
        if not callers or not needs_of(body) & callers:
            problems.append(f"release.yml job {name!r} publishes without needing the framework-compat job")
        cond = re.search(r"^    if:\s*(.+)$", body, re.M)
        if cond and re.search(r"always\(\)|cancelled\(\)|failure\(\)", cond.group(1)):
            problems.append(f"release.yml job {name!r} has `if: {cond.group(1).strip()}`, which runs it after a failed matrix")
    return problems


SELF_TESTS = (
    ("a publish job that needs nothing", lambda r: r.replace("    needs: framework-compat\n", "")),
    ("publish forced to run after a failure", lambda r: r.replace("    needs: framework-compat\n", "    needs: framework-compat\n    if: always()\n")),
    ("a second job that publishes without the matrix", lambda r: r + "\n  snapshot:\n    runs-on: ubuntu-latest\n    steps:\n      - run: ./gradlew publish\n"),
    ("a JReleaser job without the matrix", lambda r: r + "\n  unguarded:\n    runs-on: ubuntu-latest\n    steps:\n      - uses: jreleaser/release-action@v2\n        with:\n          arguments: deploy\n"),
    ("a commented-out matrix call", lambda r: r.replace("    uses: ./.github/workflows/framework-compat.yml", "    # uses: ./.github/workflows/framework-compat.yml\n    runs-on: ubuntu-latest")),
)
ACCEPTED = (
    ("needs as a block list, matrix second", lambda r: r.replace("    needs: framework-compat\n", "    needs:\n      - other\n      - framework-compat\n")),
    ("CRLF line endings", lambda r: r.replace("\n", "\r\n")),
)


def main():
    release = (WORKFLOWS / "release.yml").read_text()
    ci = (WORKFLOWS / "ci.yml").read_text()
    problems = check(release, ci, (WORKFLOWS / "framework-compat.yml").exists())
    if "--self-test" in sys.argv and not problems:
        for label, mutate in SELF_TESTS:
            assert check(mutate(release), ci, True), f"self-test: {label} must be refused"
        for label, mutate in ACCEPTED:
            assert not check(mutate(release), ci, True), f"self-test: {label} must be accepted"
    for p in problems:
        print("FAIL:", p)
    if problems:
        sys.exit(1)
    print("ok: publish waits for the framework-compat matrix CI also runs")


if __name__ == "__main__":
    main()
