#!/usr/bin/env python3
"""Changelog fragments: one file per change under changelog.d/, assembled at release time.

Every pull request used to add its entry at the top of CHANGELOG.md's `## Unreleased`, so each
merge left the other open pull requests conflicting in that file. A pull request now adds
`changelog.d/<issue>-<slug>.md` holding exactly the bullet text it would have put there, and
leaves CHANGELOG.md alone. The release pull request runs `assemble`, which writes the fragments
into the new version's section and deletes them.

Subcommands:

  check [--base REV] [--release]
      Validates every fragment. With --base, also compares CHANGELOG.md with its content at REV:
      without --release any change fails; with --release (the release pull request, which carries
      the override label) every version section present at REV must be unchanged and no fragment
      may remain.
  assemble --version V --date YYYY-MM-DD [--dry-run]
      Writes `## V - YYYY-MM-DD` in place of `## Unreleased` (or above the newest version when
      there is none): the fragments in filename order, then any text left under `## Unreleased`.
      Deletes the fragments. Refuses a malformed fragment, an existing section for V, or an empty
      release. --dry-run prints the new CHANGELOG.md and changes nothing.
  verify-release --version V
      Fails unless CHANGELOG.md has a section for V and no fragment is pending. The release
      workflow runs it before a live publish.

Pure standard library; deterministic: the output depends only on the files and the arguments.
"""
import argparse
import datetime
from pathlib import Path
import re
import subprocess
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "release"))
from release_version import validate as validate_version  # noqa: E402

FRAGMENT_DIR = "changelog.d"
CHANGELOG = "CHANGELOG.md"
# Files in changelog.d/ that are documentation, not fragments.
IGNORED = frozenset({"README.md"})
NAME = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*\.md")
UNRELEASED = "## Unreleased"


class ChangelogError(Exception):
    pass


def natural_key(name):
    """Filename order with digit runs compared as numbers: 99-x.md before 723-x.md."""
    return [(0, int(part), "") if part.isdigit() else (1, 0, part)
            for part in re.split(r"(\d+)", name) if part]


def fragment_errors(name, data):
    """Every rule a fragment breaks, as messages; empty when the fragment is well formed."""
    errors = []
    if not NAME.fullmatch(name):
        errors.append("name must be lower-case words, digits and single hyphens ending in .md, "
                      "for example 723-supporting-facts-ids.md")
    try:
        text = data.decode("utf-8")
    except UnicodeDecodeError:
        return errors + ["is not valid UTF-8"]
    if not text.strip():
        return errors + ["is empty"]
    if "\r" in text:
        errors.append("has a carriage return; use LF line endings")
    if "\t" in text:
        errors.append("has a tab; indent with spaces")
    if not text.endswith("\n"):
        errors.append("must end with a newline")
    elif text.endswith("\n\n"):
        errors.append("ends with a blank line")
    lines = text.rstrip("\n").split("\n")
    if not lines[0].startswith("- "):
        errors.append("line 1: must start a bullet with '- '")
    for number, line in enumerate(lines, 1):
        if line != line.rstrip():
            errors.append(f"line {number}: trailing whitespace")
        if not line:
            if number > 1 and not lines[number - 2]:
                errors.append(f"line {number}: two blank lines in a row")
            continue
        if number > 1 and not lines[number - 2] and not line.startswith("- "):
            errors.append(f"line {number}: after a blank line, start a new bullet with '- '")
        elif not line.startswith(("- ", " ")):
            errors.append(f"line {number}: must start a bullet with '- ' or continue one with "
                          "indentation (headings and other text belong to the release)")
    return errors


def fragment_paths(root):
    """Every entry in changelog.d/ that is not one of its documentation files."""
    directory = root / FRAGMENT_DIR
    if not directory.exists():
        return []
    if directory.is_symlink() or not directory.is_dir():
        raise ChangelogError(f"{FRAGMENT_DIR} must be a directory")
    return sorted((p for p in directory.iterdir() if p.name not in IGNORED),
                  key=lambda p: natural_key(p.name))


def load_fragments(root):
    """(name, text) for every fragment, in assembly order; raises with every problem found."""
    problems, fragments = [], []
    for path in fragment_paths(root):
        label = f"{FRAGMENT_DIR}/{path.name}"
        if path.is_symlink() or not path.is_file():
            problems.append(f"{label}: must be a regular file")
            continue
        data = path.read_bytes()
        errors = fragment_errors(path.name, data)
        problems.extend(f"{label}: {error}" for error in errors)
        if not errors:
            fragments.append((path.name, data.decode("utf-8")))
    if problems:
        raise ChangelogError("\n".join(problems))
    return fragments


def sections(text):
    """(preamble, [(heading, raw section text)]), split on lines starting with '## '."""
    lines = text.splitlines(keepends=True)
    starts = [i for i, line in enumerate(lines) if line.startswith("## ")]
    if not starts:
        return text, []
    bounds = starts + [len(lines)]
    return ("".join(lines[:starts[0]]),
            [(lines[a].rstrip("\n"), "".join(lines[a:b])) for a, b in zip(bounds, bounds[1:])])


def published(text):
    """Every section but `## Unreleased`, keyed by heading. A repeated heading is refused."""
    result = {}
    for heading, raw in sections(text)[1]:
        if heading == UNRELEASED:
            continue
        if heading in result:
            raise ChangelogError(f"{CHANGELOG}: heading {heading!r} appears twice")
        result[heading] = raw
    return result


def version_of(heading):
    return heading[3:].split(" - ", 1)[0].strip()


def assemble_text(text, fragments, version, date):
    """The new CHANGELOG.md text: the release section for version, built from the fragments."""
    validate_version(version)
    if not re.fullmatch(r"\d{4}-\d{2}-\d{2}", date):
        raise ChangelogError("date must be YYYY-MM-DD")
    datetime.date.fromisoformat(date)
    preamble, parts = sections(text)
    if any(version_of(heading) == version for heading, _ in parts):
        raise ChangelogError(f"{CHANGELOG} already has a section for {version}")
    unreleased = [i for i, (heading, _) in enumerate(parts) if heading == UNRELEASED]
    if len(unreleased) > 1:
        raise ChangelogError(f"{CHANGELOG} has more than one {UNRELEASED}")
    published(text)
    blocks = [body.rstrip("\n") for _, body in fragments]
    if unreleased:
        left = parts[unreleased[0]][1].split("\n", 1)[1] if "\n" in parts[unreleased[0]][1] else ""
        if left.strip():
            blocks.append(left.strip("\n"))
    if not blocks:
        raise ChangelogError("nothing to release: no fragment and no text under " + UNRELEASED)
    section = f"## {version} - {date}\n\n" + "\n\n".join(blocks) + "\n"
    raws = [raw for _, raw in parts]
    if unreleased:
        index = unreleased[0]
        raws[index] = section + ("\n" if index + 1 < len(raws) else "")
    else:
        if parts:
            raws.insert(0, section + "\n")
        else:
            preamble = preamble.rstrip("\n") + "\n\n" if preamble.strip() else ""
            raws.append(section)
    return preamble + "".join(raws)


def git_show(root, rev, path):
    """A file's bytes at rev, or None when it does not exist there."""
    result = subprocess.run(["git", "-C", str(root), "cat-file", "-e", f"{rev}:{path}"],
                            capture_output=True)
    if result.returncode != 0:
        verify = subprocess.run(["git", "-C", str(root), "rev-parse", "--verify", f"{rev}^{{commit}}"],
                                capture_output=True)
        if verify.returncode != 0:
            raise ChangelogError(f"base revision {rev!r} is not a commit in this repository")
        return None
    return subprocess.run(["git", "-C", str(root), "show", f"{rev}:{path}"],
                          capture_output=True, check=True).stdout


def check(root, base=None, release=False):
    """Every problem with the fragments and with CHANGELOG.md's change since base."""
    problems = []
    try:
        fragments = load_fragments(root)
    except ChangelogError as exc:
        problems.extend(str(exc).splitlines())
        fragments = None
    if base is None:
        return problems
    before = git_show(root, base, CHANGELOG)
    path = root / CHANGELOG
    after = path.read_bytes() if path.is_file() else None
    if not release:
        if before != after:
            problems.append(
                f"{CHANGELOG} changed. Put the entry in {FRAGMENT_DIR}/<issue>-<slug>.md instead "
                f"(see {FRAGMENT_DIR}/README.md); only the release pull request, labelled "
                "changelog-release, edits CHANGELOG.md.")
        return problems
    if after is None:
        return problems + [f"{CHANGELOG} is missing"]
    try:
        old = published(before.decode("utf-8")) if before is not None else {}
        new = published(after.decode("utf-8"))
    except (UnicodeDecodeError, ChangelogError) as exc:
        return problems + [str(exc)]
    for heading, raw in old.items():
        if heading not in new:
            problems.append(f"{CHANGELOG}: published section {heading!r} was removed or renamed")
        elif new[heading] != raw:
            problems.append(f"{CHANGELOG}: published section {heading!r} was edited")
    if fragment_paths(root):
        problems.append(f"release pull request: {FRAGMENT_DIR}/ still holds fragments; run assemble")
    return problems


def verify_release(root, version):
    path = root / CHANGELOG
    headings = [h for h, _ in sections(path.read_text(encoding="utf-8"))[1]] if path.is_file() else []
    problems = []
    if not any(version_of(h) == version for h in headings if h != UNRELEASED):
        problems.append(f"{CHANGELOG} has no section for {version}; run assemble in the release pull request")
    if fragment_paths(root):
        problems.append(f"{FRAGMENT_DIR}/ still holds fragments that are not in the release")
    return problems


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", type=Path, default=HERE.parents[1])
    sub = parser.add_subparsers(dest="command", required=True)
    p_check = sub.add_parser("check")
    p_check.add_argument("--base")
    p_check.add_argument("--release", action="store_true")
    p_assemble = sub.add_parser("assemble")
    p_assemble.add_argument("--version", required=True)
    p_assemble.add_argument("--date", required=True)
    p_assemble.add_argument("--dry-run", action="store_true")
    p_verify = sub.add_parser("verify-release")
    p_verify.add_argument("--version", required=True)
    args = parser.parse_args(argv)
    root = args.root
    try:
        if args.command == "check":
            if args.release and args.base is None:
                raise ChangelogError("--release needs --base")
            problems = check(root, args.base, args.release)
        elif args.command == "verify-release":
            problems = verify_release(root, args.version)
        else:
            fragments = load_fragments(root)
            path = root / CHANGELOG
            text = assemble_text(path.read_text(encoding="utf-8"), fragments, args.version, args.date)
            if args.dry_run:
                sys.stdout.write(text)
                return 0
            path.write_text(text, encoding="utf-8")
            for name, _ in fragments:
                (root / FRAGMENT_DIR / name).unlink()
            print(f"assembled {len(fragments)} fragment(s) into {CHANGELOG} as {args.version}")
            return 0
    except (ChangelogError, ValueError, OSError) as exc:
        print(f"FAIL: {exc}", file=sys.stderr)
        return 1
    for problem in problems:
        print(f"FAIL: {problem}", file=sys.stderr)
    if problems:
        return 1
    print(f"ok: {args.command}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
