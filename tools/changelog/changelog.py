#!/usr/bin/env python3
"""Changelog fragments: one file per change under changelog.d/, assembled at release time.

Every pull request used to add its entry at the top of CHANGELOG.md's `## Unreleased`, so each
merge left the other open pull requests conflicting in that file. A pull request now adds
`changelog.d/<issue>-<slug>.md` holding exactly the bullet text it would have put there, and
leaves CHANGELOG.md alone. The release pull request runs `assemble`, which writes the fragments
into the new version's section and deletes them.

Subcommands:

  check [--base REV] [--release]
      Validates every fragment, and refuses a symlinked CHANGELOG.md. With --base, also compares
      with REV. Without --release, any change to CHANGELOG.md fails, and so does deleting or
      changing a fragment that REV already holds. With --release (the release pull request, which
      carries the override label): every version section present at REV must be unchanged, no
      fragment may remain, exactly one version section must be new, and every fragment REV held
      and REV's text under `## Unreleased` must appear verbatim in it.
  assemble --version V --date YYYY-MM-DD [--dry-run]
      Writes `## V - YYYY-MM-DD` in place of `## Unreleased` (or above the newest version when
      there is none): the fragments in filename order, then any text left under `## Unreleased`.
      Deletes the fragments. Refuses a malformed fragment, an existing section for V, or an empty
      release. All or nothing: CHANGELOG.md is replaced by one rename, and if a fragment cannot be
      deleted the original CHANGELOG.md and every fragment are put back. --dry-run prints the new
      CHANGELOG.md and changes nothing.
  verify-release --version V
      Fails unless CHANGELOG.md has a non-empty section for V and no fragment is pending. Every
      workflow a release tag triggers runs it before it publishes anything.

Pure standard library; deterministic: the output depends only on the files and the arguments.
"""
import argparse
import datetime
import os
from pathlib import Path
import re
import stat
import subprocess
import sys
import tempfile

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent / "release"))
from release_version import validate as validate_version  # noqa: E402

FRAGMENT_DIR = "changelog.d"
CHANGELOG = "CHANGELOG.md"
# Files in changelog.d/ that are documentation, not fragments.
IGNORED = frozenset({"README.md"})
NAME = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*\.md")
UNRELEASED = "## Unreleased"
# A Markdown ATX heading, indented or not: the release owns the headings.
HEADING = re.compile(r"\s*#{1,6}(\s|$)")


class ChangelogError(Exception):
    pass


def natural_key(name):
    """Filename order with digit runs compared as numbers: 99-x.md before 723-x.md."""
    return [(0, int(part), "") if part.isdigit() else (1, 0, part)
            for part in re.split(r"(\d+)", name) if part]


def assembly_key(name):
    """Natural order, then the plain name, so names with equal natural keys (01-a.md, 1-a.md)
    still have one order whatever the directory listing returns."""
    return natural_key(name), name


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
        if HEADING.match(line):
            errors.append(f"line {number}: a heading, indented or not, belongs to the release")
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
                  key=lambda p: assembly_key(p.name))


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


def changelog_path(root):
    """CHANGELOG.md as a regular file in root, never through a symlink."""
    path = root / CHANGELOG
    if path.is_symlink():
        raise ChangelogError(f"{CHANGELOG} must be a regular file, not a symlink")
    return path


def read_changelog(root):
    path = changelog_path(root)
    if not path.is_file():
        raise ChangelogError(f"{CHANGELOG} is missing")
    return path.read_bytes().decode("utf-8")


def unreleased_body(text):
    """The text under `## Unreleased`, stripped of surrounding blank lines; '' when absent."""
    for heading, raw in sections(text)[1]:
        if heading == UNRELEASED:
            return raw.split("\n", 1)[1].strip("\n") if "\n" in raw else ""
    return ""


def section_body(raw):
    return raw.split("\n", 1)[1].strip("\n") if "\n" in raw else ""


def write_atomic(path, text):
    """Replaces path with text in one rename, keeping its mode; nothing changes on failure."""
    mode = stat.S_IMODE(path.stat().st_mode) if path.exists() else 0o644
    fd, temporary = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.", suffix=".tmp")
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="") as handle:
            handle.write(text)
        os.chmod(temporary, mode)
        os.replace(temporary, path)
    except BaseException:
        try:
            os.unlink(temporary)
        except OSError:
            pass
        raise


def assemble(root, version, date):
    """Writes the release section and deletes the fragments, or leaves every file as it was."""
    fragments = load_fragments(root)
    path = changelog_path(root)
    original = read_changelog(root)
    write_atomic(path, assemble_text(original, fragments, version, date))
    removed = []
    try:
        for name, text in fragments:
            (root / FRAGMENT_DIR / name).unlink()
            removed.append((name, text))
    except OSError as exc:
        restore = []
        for name, text in removed:
            try:
                (root / FRAGMENT_DIR / name).write_bytes(text.encode("utf-8"))
            except OSError:
                restore.append(f"{FRAGMENT_DIR}/{name}")
        try:
            write_atomic(path, original)
        except OSError:
            restore.append(CHANGELOG)
        if restore:
            raise ChangelogError(f"could not delete a fragment ({exc}), and could not restore "
                                 + ", ".join(restore)) from exc
        raise ChangelogError(f"could not delete a fragment ({exc}); {CHANGELOG} and every "
                             "fragment were left as they were") from exc
    return fragments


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


def base_fragments(root, rev):
    """{name: bytes} for every fragment committed at rev."""
    listing = subprocess.run(["git", "-C", str(root), "ls-tree", "--name-only", f"{rev}:{FRAGMENT_DIR}"],
                             capture_output=True, text=True)
    if listing.returncode != 0:
        return {}
    return {name: git_show(root, rev, f"{FRAGMENT_DIR}/{name}")
            for name in listing.stdout.splitlines() if name and name not in IGNORED}


def check(root, base=None, release=False):
    """Every problem with the fragments and with CHANGELOG.md's change since base."""
    problems = []
    try:
        load_fragments(root)
    except ChangelogError as exc:
        problems.extend(str(exc).splitlines())
    path = root / CHANGELOG
    if path.is_symlink():
        problems.append(f"{CHANGELOG} must be a regular file, not a symlink")
    if base is None:
        return problems
    before = git_show(root, base, CHANGELOG)
    after = path.read_bytes() if path.is_file() and not path.is_symlink() else None
    committed = base_fragments(root, base)
    directory = root / FRAGMENT_DIR
    if not release:
        if before != after:
            problems.append(
                f"{CHANGELOG} changed. Put the entry in {FRAGMENT_DIR}/<issue>-<slug>.md instead "
                f"(see {FRAGMENT_DIR}/README.md); only the release pull request, labelled "
                "changelog-release, edits CHANGELOG.md.")
        for name, data in sorted(committed.items()):
            current = directory / name
            if not current.is_file() or current.is_symlink():
                problems.append(f"{FRAGMENT_DIR}/{name} is already on the base branch and was "
                                "deleted; only the release pull request removes fragments")
            elif current.read_bytes() != data:
                problems.append(f"{FRAGMENT_DIR}/{name} is already on the base branch and was "
                                "modified; another pull request's entry is not this one's to change")
        return problems
    if after is None:
        return problems + [f"{CHANGELOG} is missing"]
    try:
        old_text = before.decode("utf-8") if before is not None else ""
        new_text = after.decode("utf-8")
        old, new = published(old_text), published(new_text)
    except (UnicodeDecodeError, ChangelogError) as exc:
        return problems + [str(exc)]
    for heading, raw in old.items():
        if heading not in new:
            problems.append(f"{CHANGELOG}: published section {heading!r} was removed or renamed")
        elif new[heading] != raw:
            problems.append(f"{CHANGELOG}: published section {heading!r} was edited")
    if fragment_paths(root):
        problems.append(f"release pull request: {FRAGMENT_DIR}/ still holds fragments; run assemble")
    added = [heading for heading in new if heading not in old]
    if len(added) != 1:
        return problems + [f"release pull request: expected exactly one new version section, "
                           f"found {len(added)}"]
    body = section_body(new[added[0]])
    for name, data in sorted(committed.items()):
        try:
            entry = data.decode("utf-8").rstrip("\n")
        except UnicodeDecodeError:
            entry = None
        if entry is None or entry not in body:
            problems.append(f"release pull request: {FRAGMENT_DIR}/{name} from the base branch "
                            f"does not appear verbatim in {added[0]!r}")
    pending = unreleased_body(old_text)
    if pending and pending not in body:
        problems.append(f"release pull request: the base branch's {UNRELEASED} text does not "
                        f"appear verbatim in {added[0]!r}")
    return problems


def verify_release(root, version):
    parts = sections(read_changelog(root))[1]
    problems = []
    matches = [raw for heading, raw in parts if heading != UNRELEASED and version_of(heading) == version]
    if not matches:
        problems.append(f"{CHANGELOG} has no section for {version}; run assemble in the release pull request")
    elif not any(section_body(raw).strip() for raw in matches):
        problems.append(f"{CHANGELOG}: the section for {version} is empty")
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
            if args.dry_run:
                text = assemble_text(read_changelog(root), load_fragments(root), args.version, args.date)
                sys.stdout.write(text)
                return 0
            fragments = assemble(root, args.version, args.date)
            print(f"assembled {len(fragments)} fragment(s) into {CHANGELOG} as {args.version}")
            return 0
    except (ChangelogError, ValueError, OSError, UnicodeDecodeError) as exc:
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
