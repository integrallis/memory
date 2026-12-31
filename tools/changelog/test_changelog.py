"""Changelog fragments: the assembler and the pull-request check, on real files and real git."""
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import unittest
from unittest import mock

from changelog import (ChangelogError, assemble_text, assembly_key, check, fragment_errors,
                       fragment_paths, load_fragments, main, verify_release)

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

    def test_a_tab_alone_is_refused(self):
        self.assertEqual(["has a tab; indent with spaces"], self.errors("- Entry\twith a tab.\n"))

    def test_an_indented_heading_is_refused(self):
        for text in ("- Entry.\n  ## Sub-section\n", "- Entry.\n   ### Fixed\n", "- Entry.\n  #\n"):
            with self.subTest(text=text):
                errors = self.errors(text)
                self.assertTrue(any("heading" in e for e in errors), errors)
        self.assertEqual([], self.errors("- Entry.\n  #723 and #696 are related.\n"))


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


class OrderAndAtomicityTest(unittest.TestCase):
    def test_equal_natural_keys_still_have_one_order(self):
        self.assertNotEqual(assembly_key("01-a.md"), assembly_key("1-a.md"))
        names = ["1-a.md", "01-a.md", "10-a.md", "2-a.md", "001-a.md"]
        self.assertEqual(["001-a.md", "01-a.md", "1-a.md", "2-a.md", "10-a.md"],
                         sorted(names, key=assembly_key))
        self.assertEqual(sorted(names, key=assembly_key), sorted(reversed(names), key=assembly_key))
        with Workspace(PREAMBLE, {n: f"- {n}\n" for n in names}) as ws:
            self.assertEqual(["001-a.md", "01-a.md", "1-a.md", "2-a.md", "10-a.md"],
                             [p.name for p in fragment_paths(ws.root)])

    @unittest.skipIf(hasattr(os, "geteuid") and os.geteuid() == 0, "root ignores permissions")
    def test_undeletable_fragments_leave_every_file_as_it_was(self):
        text = PREAMBLE + "## Unreleased\n\n" + PUBLISHED
        with Workspace(text, {"1-a.md": "- A.\n", "2-b.md": "- B.\n"}) as ws:
            directory = ws.root / "changelog.d"
            os.chmod(ws.root / "CHANGELOG.md", 0o640)
            os.chmod(directory, 0o555)
            try:
                result = run(ws.root, "assemble", "--version", "0.2.0", "--date", "2027-02-01")
            finally:
                os.chmod(directory, 0o755)
            self.assertEqual(1, result.returncode)
            self.assertIn("left as they were", result.stderr)
            self.assertEqual(text, ws.changelog())
            self.assertEqual(0o640, os.stat(ws.root / "CHANGELOG.md").st_mode & 0o777)
            self.assertEqual(["1-a.md", "2-b.md", "README.md"], ws.names())
            self.assertEqual([], [p.name for p in ws.root.iterdir() if p.name.endswith(".tmp")])

    @unittest.skipIf(hasattr(os, "geteuid") and os.geteuid() == 0, "root ignores permissions")
    def test_an_unwritable_root_changes_nothing(self):
        text = PREAMBLE + "## Unreleased\n"
        with Workspace(text, {"1-a.md": "- A.\n"}) as ws:
            os.chmod(ws.root, 0o555)
            try:
                result = run(ws.root, "assemble", "--version", "0.1.0", "--date", "2027-01-05")
            finally:
                os.chmod(ws.root, 0o755)
            self.assertEqual(1, result.returncode)
            self.assertEqual(text, ws.changelog())
            self.assertEqual(["1-a.md", "README.md"], ws.names())

    def test_a_failure_after_some_deletions_restores_them(self):
        # Fault injection: the real unlink runs on real files, and the second call fails, as a
        # file that cannot be deleted mid-way would. Permissions cannot fail one file of a
        # directory alone on Linux.
        text = PREAMBLE + "## Unreleased\n"
        frags = {"1-a.md": "- A.\n", "2-b.md": "- B.\n", "3-c.md": "- C.\n"}
        real = Path.unlink
        calls = []

        def unlink(path, *args, **kwargs):
            calls.append(path.name)
            if len(calls) == 2:
                raise PermissionError("injected")
            return real(path, *args, **kwargs)

        with Workspace(text, frags) as ws, mock.patch.object(Path, "unlink", unlink):
            self.assertEqual(1, main(["--root", str(ws.root), "assemble", "--version", "0.1.0",
                                      "--date", "2027-01-05"]))
            self.assertEqual(text, ws.changelog())
            self.assertEqual(["1-a.md", "2-b.md", "3-c.md", "README.md"], ws.names())
            self.assertEqual("- A.\n", (ws.root / "changelog.d" / "1-a.md").read_text())

    def test_a_symlinked_changelog_is_refused_everywhere(self):
        with Workspace(PREAMBLE + PUBLISHED, {"1-a.md": "- A.\n"}) as ws:
            real = ws.root / "real.md"
            (ws.root / "CHANGELOG.md").rename(real)
            (ws.root / "CHANGELOG.md").symlink_to(real)
            self.assertTrue(any("symlink" in p for p in check(ws.root)))
            result = run(ws.root, "assemble", "--version", "0.2.0", "--date", "2027-02-01")
            self.assertEqual(1, result.returncode)
            self.assertIn("symlink", result.stderr)
            self.assertEqual(PREAMBLE + PUBLISHED, real.read_text())
            self.assertEqual(1, run(ws.root, "verify-release", "--version", "0.1.0").returncode)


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

    def test_a_pull_request_may_not_delete_or_change_a_fragment_already_on_base(self):
        for label, act, message in (
            ("deleted", lambda ws: (ws.root / "changelog.d" / "840-other.md").unlink(), "was deleted"),
            ("modified", lambda ws: ws.write("840-other.md", "- Reworded.\n"), "was modified"),
        ):
            with self.subTest(label), Workspace(self.BASE, {"840-other.md": "- Other PR.\n"}) as ws:
                base = ws.commit()
                act(ws)
                ws.write("1-mine.md", "- Mine.\n")
                problems = check(ws.root, base)
                self.assertEqual(1, len(problems), problems)
                self.assertIn(message, problems[0])
        with Workspace(self.BASE, {"840-other.md": "- Other PR.\n"}) as ws:
            base = ws.commit()
            ws.write("1-mine.md", "- Mine.\n")
            self.assertEqual([], check(ws.root, base))

    def test_release_mode_requires_every_entry_verbatim_in_one_new_section(self):
        frags = {"1-a.md": "- One.\n", "2-b.md": "- Two,\n  wrapped.\n"}
        good = (PREAMBLE + "## 0.2.0 - 2027-02-01\n\n- One.\n\n- Two,\n  wrapped.\n\n- Base entry.\n\n"
                + PUBLISHED)
        cases = {
            "dropped fragment": (good.replace("- Two,\n  wrapped.\n\n", ""), "2-b.md"),
            "altered fragment": (good.replace("wrapped.", "re-wrapped."), "2-b.md"),
            "dropped Unreleased text": (good.replace("- Base entry.\n\n", ""), "Unreleased"),
            "two new sections": (good.replace("## 0.2.0 - 2027-02-01\n\n- One.\n\n",
                                              "## 0.3.0 - 2027-03-01\n\n- One.\n\n## 0.2.0 - 2027-02-01\n\n"),
                                 "exactly one new version section"),
        }
        with Workspace(self.BASE, frags) as ws:
            base = ws.commit()
            for name in frags:
                (ws.root / "changelog.d" / name).unlink()
            (ws.root / "CHANGELOG.md").write_text(good, encoding="utf-8")
            self.assertEqual([], check(ws.root, base, release=True))
            for label, (text, message) in cases.items():
                with self.subTest(label):
                    (ws.root / "CHANGELOG.md").write_text(text, encoding="utf-8")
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

    def test_an_empty_section_is_refused(self):
        for text in (PREAMBLE + "## 0.1.0 - 2027-01-05\n", PREAMBLE + "## 0.1.0 - 2027-01-05\n\n\n"
                     + "## 0.0.9 - 2026-12-01\n\n- Older.\n"):
            with self.subTest(text=text), Workspace(text) as ws:
                self.assertEqual(["CHANGELOG.md: the section for 0.1.0 is empty"],
                                 verify_release(ws.root, "0.1.0"))

    def test_every_workflow_a_release_tag_triggers_gates_before_publishing(self):
        # Exhaustive over .github/workflows: a workflow whose push trigger names tags must run
        # verify-release before its first publishing command.
        publishing = re.compile(r"docker push|gh release (create|upload|edit)|arguments:\s*deploy")
        tagged = []
        for path in sorted((REPO / ".github" / "workflows").glob("*.yml")):
            text = "\n".join(re.sub(r"(^|\s)#.*$", "", line)
                             for line in path.read_text(encoding="utf-8").splitlines())
            trigger = text.split("\njobs:", 1)[0]
            if not re.search(r"^    tags:", trigger, re.M):
                continue
            tagged.append(path.name)
            gate = text.find("tools/changelog/changelog.py verify-release")
            first = publishing.search(text)
            with self.subTest(workflow=path.name):
                self.assertNotEqual(-1, gate, "no verify-release step")
                self.assertIsNotNone(first, "a tag-triggered workflow with no publishing step")
                self.assertLess(gate, first.start(), "verify-release runs after publishing")
        self.assertEqual(["container.yml", "native-image.yml", "release.yml"], tagged)

    def test_code_owners_cover_the_checks_and_their_rules(self):
        # A pull request must not change the changelog check, the release gates or the fragment
        # rules without code-owner review.
        lines = [line.split() for line in
                 (REPO / ".github" / "CODEOWNERS").read_text(encoding="utf-8").splitlines()
                 if line.strip() and not line.lstrip().startswith("#")]
        rules = {parts[0]: parts[1:] for parts in lines}
        for pattern in ("/.github/**", "/tools/**", "/changelog.d/README.md"):
            with self.subTest(pattern=pattern):
                self.assertIn(pattern, rules)
                self.assertTrue(rules[pattern] and all(o.startswith("@") for o in rules[pattern]))

    def test_the_repository_itself(self):
        # main carries the Unreleased base and no version section yet, and every committed
        # fragment is well formed.
        self.assertEqual([], check(REPO))
        self.assertTrue(verify_release(REPO, "0.1.0"))


if __name__ == "__main__":
    unittest.main()
