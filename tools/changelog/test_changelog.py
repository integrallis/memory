"""Changelog fragments: the assembler and the pull-request check, on real files and real git."""
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import unittest

from changelog import (ChangelogError, assemble_text, check, fragment_errors, load_fragments,
                       main, verify_release)

HERE = Path(__file__).resolve().parent
REPO = HERE.parents[1]
SCRIPT = HERE / "changelog.py"

PREAMBLE = "# Changelog\n\nRecords what has changed in the codebase.\n\n"
PUBLISHED = "## 0.1.0 - 2027-01-05\n\n- First release entry.\n  Continued.\n\n### Fixed\n- A fix.\n"


def git(root, *args):
    return subprocess.run(["git", "-C", str(root), *args], check=True, capture_output=True,
                          text=True).stdout.strip()


class Workspace:
    """A temporary repository with a CHANGELOG.md, fragments and a real git history."""

    def __init__(self, changelog, fragments=None):
        self.dir = tempfile.TemporaryDirectory()
        self.root = Path(self.dir.name)
        (self.root / "CHANGELOG.md").write_text(changelog, encoding="utf-8")
        (self.root / "changelog.d").mkdir()
        (self.root / "changelog.d" / "README.md").write_text("# Fragments\n\nNot a fragment.\n")
        for name, text in (fragments or {}).items():
            self.write(name, text)

    def write(self, name, text):
        path = self.root / "changelog.d" / name
        path.write_bytes(text if isinstance(text, bytes) else text.encode("utf-8"))

    def commit(self):
        if not (self.root / ".git").exists():
            git(self.root, "init", "-q", "-b", "main")
            git(self.root, "config", "user.email", "test@example.invalid")
            git(self.root, "config", "user.name", "test")
            git(self.root, "config", "commit.gpgsign", "false")
        git(self.root, "add", "-A")
        git(self.root, "commit", "-q", "--allow-empty", "-m", "state")
        return git(self.root, "rev-parse", "HEAD")

    def changelog(self):
        return (self.root / "CHANGELOG.md").read_text(encoding="utf-8")

    def names(self):
        return sorted(p.name for p in (self.root / "changelog.d").iterdir())

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.dir.cleanup()


def run(root, *args):
    return subprocess.run([sys.executable, str(SCRIPT), "--root", str(root), *args],
                          capture_output=True, text=True)


class FragmentRulesTest(unittest.TestCase):
    def errors(self, text, name="723-ids.md"):
        return fragment_errors(name, text.encode("utf-8") if isinstance(text, str) else text)

    def test_well_formed_fragments_pass(self):
        for text in ("- One line.\n",
                     "- Wrapped entry that\n  continues here (#723).\n",
                     "- First bullet.\n- Breaking: second bullet.\n",
                     "- Parent.\n  - Nested.\n    Nested continued.\n",
                     "- First.\n\n- Second after a blank line.\n"):
            with self.subTest(text=text):
                self.assertEqual([], self.errors(text))

    def test_names(self):
        for name in ("723.md", "723-supporting-facts-ids.md", "models-392-context.md"):
            with self.subTest(name=name):
                self.assertEqual([], self.errors("- Entry.\n", name))
        for name in ("723.txt", "723_ids.md", "Fix.md", "-723.md", "723--ids.md", "723.md.md", ".md"):
            with self.subTest(name=name):
                self.assertTrue(self.errors("- Entry.\n", name))

    def test_each_rule_is_enforced(self):
        cases = {
            "empty": "",
            "only whitespace": "  \n",
            "no bullet": "The benchmark loads HotpotQA.\n",
            "heading": "### Fixed\n- Entry.\n",
            "heading inside": "- Entry.\n## 0.2.0\n",
            "prose line": "- Entry.\nUnindented continuation.\n",
            "no final newline": "- Entry.",
            "trailing blank line": "- Entry.\n\n",
            "trailing whitespace": "- Entry. \n",
            "tab": "- Entry.\n\tindented with a tab\n",
            "carriage return": "- Entry.\r\n",
            "two blank lines": "- One.\n\n\n- Two.\n",
            "continuation after blank": "- One.\n\n  stray continuation\n",
            "leading blank line": "\n- Entry.\n",
        }
        for label, text in cases.items():
            with self.subTest(label):
                self.assertTrue(self.errors(text), label)
        self.assertEqual(["is not valid UTF-8"], self.errors(b"- \xff\n"))


class AssembleTest(unittest.TestCase):
    def test_first_release_takes_fragments_then_the_unreleased_base(self):
        text = PREAMBLE + "## Unreleased\n\n- Base entry one.\n\n### Security\n- Base two.\n"
        out = assemble_text(text, [("a.md", "- Fragment A.\n"), ("b.md", "- Fragment B.\n")],
                            "0.1.0", "2027-01-05")
        self.assertEqual(PREAMBLE + "## 0.1.0 - 2027-01-05\n\n- Fragment A.\n\n- Fragment B.\n\n"
                         "- Base entry one.\n\n### Security\n- Base two.\n", out)

    def test_later_release_keeps_published_sections_byte_for_byte(self):
        text = PREAMBLE + "## Unreleased\n\n" + PUBLISHED
        out = assemble_text(text, [("9.md", "- New.\n")], "0.2.0", "2027-02-01")
        self.assertEqual(PREAMBLE + "## 0.2.0 - 2027-02-01\n\n- New.\n\n" + PUBLISHED, out)

    def test_without_unreleased_heading_inserts_above_the_newest_version(self):
        out = assemble_text(PREAMBLE + PUBLISHED, [("9.md", "- New.\n")], "0.2.0", "2027-02-01")
        self.assertEqual(PREAMBLE + "## 0.2.0 - 2027-02-01\n\n- New.\n\n" + PUBLISHED, out)

    def test_without_any_section_appends_after_the_preamble(self):
        out = assemble_text("# Changelog\n", [("9.md", "- New.\n")], "0.1.0", "2027-02-01")
        self.assertEqual("# Changelog\n\n## 0.1.0 - 2027-02-01\n\n- New.\n", out)

    def test_refusals(self):
        text = PREAMBLE + "## Unreleased\n\n" + PUBLISHED
        frag = [("9.md", "- New.\n")]
        for label, args in {
            "existing version": (text, frag, "0.1.0", "2027-02-01"),
            "nothing to release": (text, [], "0.2.0", "2027-02-01"),
            "snapshot": (text, frag, "0.2.0-SNAPSHOT", "2027-02-01"),
            "bad version": (text, frag, "v0.2.0", "2027-02-01"),
            "bad date": (text, frag, "0.2.0", "2027-2-1"),
            "impossible date": (text, frag, "0.2.0", "2027-02-30"),
            "two unreleased": (PREAMBLE + "## Unreleased\n\n## Unreleased\n", frag, "0.2.0", "2027-02-01"),
            "duplicate heading": (PREAMBLE + PUBLISHED + PUBLISHED, frag, "0.2.0", "2027-02-01"),
        }.items():
            with self.subTest(label), self.assertRaises((ChangelogError, ValueError)):
                assemble_text(*args)

    def test_cli_writes_deletes_fragments_in_natural_order_and_keeps_readme(self):
        frags = {"723-b.md": "- Seven two three.\n", "99-a.md": "- Ninety nine.\n",
                 "slug.md": "- Slug.\n"}
        with Workspace(PREAMBLE + "## Unreleased\n\n" + PUBLISHED, frags) as ws:
            result = run(ws.root, "assemble", "--version", "0.2.0", "--date", "2027-02-01")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(PREAMBLE + "## 0.2.0 - 2027-02-01\n\n- Ninety nine.\n\n"
                             "- Seven two three.\n\n- Slug.\n\n" + PUBLISHED, ws.changelog())
            self.assertEqual(["README.md"], ws.names())

    def test_cli_is_deterministic(self):
        outputs = []
        for order in (("a.md", "b.md"), ("b.md", "a.md")):
            with Workspace(PREAMBLE + "## Unreleased\n", {}) as ws:
                for name in order:
                    ws.write(name, f"- {name}\n")
                self.assertEqual(0, run(ws.root, "assemble", "--version", "0.1.0", "--date",
                                        "2027-01-05").returncode)
                outputs.append(ws.changelog())
        self.assertEqual(outputs[0], outputs[1])

    def test_cli_refuses_a_malformed_fragment_and_changes_nothing(self):
        text = PREAMBLE + "## Unreleased\n"
        with Workspace(text, {"1-good.md": "- Good.\n", "2-bad.md": "No bullet.\n"}) as ws:
            result = run(ws.root, "assemble", "--version", "0.1.0", "--date", "2027-01-05")
            self.assertEqual(1, result.returncode)
            self.assertIn("changelog.d/2-bad.md: line 1", result.stderr)
            self.assertEqual(text, ws.changelog())
            self.assertEqual(["1-good.md", "2-bad.md", "README.md"], ws.names())

    def test_cli_refuses_a_directory_or_symlink_fragment(self):
        with Workspace(PREAMBLE + "## Unreleased\n", {"1-good.md": "- Good.\n"}) as ws:
            (ws.root / "changelog.d" / "2-dir.md").mkdir()
            (ws.root / "changelog.d" / "3-link.md").symlink_to(ws.root / "changelog.d" / "1-good.md")
            with self.assertRaises(ChangelogError) as caught:
                load_fragments(ws.root)
            self.assertIn("2-dir.md: must be a regular file", str(caught.exception))
            self.assertIn("3-link.md: must be a regular file", str(caught.exception))

    def test_dry_run_prints_and_changes_nothing(self):
        text = PREAMBLE + "## Unreleased\n"
        with Workspace(text, {"1.md": "- One.\n"}) as ws:
            result = run(ws.root, "assemble", "--version", "0.1.0", "--date", "2027-01-05", "--dry-run")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(PREAMBLE + "## 0.1.0 - 2027-01-05\n\n- One.\n", result.stdout)
            self.assertEqual(text, ws.changelog())
            self.assertEqual(["1.md", "README.md"], ws.names())

    def test_the_repository_changelog_assembles_with_its_text_kept_whole(self):
        real = (REPO / "CHANGELOG.md").read_text(encoding="utf-8")
        head, unreleased, rest = real.partition("## Unreleased\n")
        self.assertTrue(unreleased, "the repository CHANGELOG.md has an Unreleased section")
        with Workspace(real, {"1-new.md": "- A fragment entry (#1).\n"}) as ws:
            result = run(ws.root, "assemble", "--version", "0.1.0", "--date", "2027-01-05")
            self.assertEqual(0, result.returncode, result.stderr)
            self.assertEqual(head + "## 0.1.0 - 2027-01-05\n\n- A fragment entry (#1).\n\n"
                             + rest.strip("\n") + "\n", ws.changelog())
            self.assertEqual([], verify_release(ws.root, "0.1.0"))


class CheckTest(unittest.TestCase):
    BASE = PREAMBLE + "## Unreleased\n\n- Base entry.\n\n" + PUBLISHED

    def test_a_pull_request_that_adds_a_fragment_passes(self):
        with Workspace(self.BASE) as ws:
            base = ws.commit()
            ws.write("840-trunk-records.md", "- Keeps unchanged trunks (#840).\n")
            ws.commit()
            self.assertEqual([], check(ws.root, base))
            self.assertEqual(0, run(ws.root, "check", "--base", base).returncode)

    def test_a_pull_request_that_edits_changelog_fails_even_with_a_fragment(self):
        for label, edit in {
            "top of Unreleased": lambda t: t.replace("## Unreleased\n\n", "## Unreleased\n\n- Mine.\n\n"),
            "published section": lambda t: t.replace("- A fix.", "- A fixed fix."),
            "preamble": lambda t: t.replace("Records", "Lists"),
            "whitespace only": lambda t: t + "\n",
        }.items():
            with self.subTest(label), Workspace(self.BASE) as ws:
                base = ws.commit()
                (ws.root / "CHANGELOG.md").write_text(edit(self.BASE), encoding="utf-8")
                ws.write("1-mine.md", "- Mine.\n")
                problems = check(ws.root, base)
                self.assertEqual(1, len(problems), problems)
                self.assertIn("CHANGELOG.md changed", problems[0])
                result = run(ws.root, "check", "--base", base)
                self.assertEqual(1, result.returncode)
                self.assertIn("changelog-release", result.stderr)

    def test_deleting_changelog_fails(self):
        with Workspace(self.BASE) as ws:
            base = ws.commit()
            (ws.root / "CHANGELOG.md").unlink()
            self.assertTrue(check(ws.root, base))
            self.assertTrue(check(ws.root, base, release=True))

    def test_a_malformed_fragment_fails_without_base_too(self):
        with Workspace(self.BASE, {"bad.md": "### Fixed\n"}) as ws:
            self.assertTrue(check(ws.root))
            result = run(ws.root, "check")
            self.assertEqual(1, result.returncode)
            self.assertIn("changelog.d/bad.md: line 1", result.stderr)
        with Workspace(self.BASE, {"Bad Name.txt": "- Entry.\n"}) as ws:
            self.assertTrue(check(ws.root))

    def test_the_assembled_release_passes_in_release_mode_only(self):
        with Workspace(self.BASE, {"1.md": "- One.\n"}) as ws:
            base = ws.commit()
            self.assertEqual(0, run(ws.root, "assemble", "--version", "0.2.0", "--date",
                                    "2027-02-01").returncode)
            ws.commit()
            self.assertEqual([], check(ws.root, base, release=True))
            self.assertEqual(0, run(ws.root, "check", "--base", base, "--release").returncode)
            self.assertTrue(check(ws.root, base))

    def test_release_mode_still_protects_published_sections_and_pending_fragments(self):
        cases = {
            "edited": (lambda t: t.replace("- A fix.", "- A fixed fix."), {}, "was edited"),
            "removed": (lambda t: t.replace(PUBLISHED, ""), {}, "was removed or renamed"),
            "renamed": (lambda t: t.replace("## 0.1.0 - 2027-01-05", "## 0.1.0 - 2027-01-06"), {},
                        "was removed or renamed"),
            "fragment left": (lambda t: t, {"2-late.md": "- Late.\n"}, "still holds fragments"),
        }
        for label, (edit, extra, message) in cases.items():
            with self.subTest(label), Workspace(self.BASE) as ws:
                base = ws.commit()
                (ws.root / "CHANGELOG.md").write_text(edit(self.BASE), encoding="utf-8")
                for name, text in extra.items():
                    ws.write(name, text)
                problems = check(ws.root, base, release=True)
                self.assertTrue(any(message in p for p in problems), problems)

    def test_release_without_base_and_unknown_base_are_refused(self):
        with Workspace(self.BASE) as ws:
            ws.commit()
            self.assertEqual(1, run(ws.root, "check", "--release").returncode)
            result = run(ws.root, "check", "--base", "0" * 40)
            self.assertEqual(1, result.returncode)
            self.assertIn("is not a commit", result.stderr)

    def test_a_base_without_changelog_counts_as_a_change(self):
        with Workspace(self.BASE) as ws:
            (ws.root / "CHANGELOG.md").unlink()
            base = ws.commit()
            (ws.root / "CHANGELOG.md").write_text(self.BASE, encoding="utf-8")
            self.assertTrue(check(ws.root, base))
            self.assertEqual([], check(ws.root, base, release=True))


class VerifyReleaseTest(unittest.TestCase):
    def test_requires_the_section_and_no_pending_fragment(self):
        with Workspace(PREAMBLE + PUBLISHED) as ws:
            self.assertEqual([], verify_release(ws.root, "0.1.0"))
            self.assertEqual(0, main(["--root", str(ws.root), "verify-release", "--version", "0.1.0"]))
            self.assertTrue(verify_release(ws.root, "0.2.0"))
            ws.write("1.md", "- Pending.\n")
            self.assertTrue(any("still holds" in p for p in verify_release(ws.root, "0.1.0")))
        with Workspace(PREAMBLE + "## Unreleased\n\n- Base.\n") as ws:
            self.assertTrue(verify_release(ws.root, "0.1.0"))

    def test_the_repository_itself(self):
        # main carries the Unreleased base and no version section yet, and every committed
        # fragment is well formed.
        self.assertEqual([], check(REPO))
        self.assertTrue(verify_release(REPO, "0.1.0"))


if __name__ == "__main__":
    unittest.main()
