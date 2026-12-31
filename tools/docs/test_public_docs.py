"""Regression tests for the public-document boundary; fixtures use invented terms."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


CHECKER = Path(__file__).with_name("check_public_docs.py")


class PublicDocsTest(unittest.TestCase):
    def check(self, files, policy=None):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / "docs").mkdir()
            for name, text in {"README.md": "Public library", "CHANGELOG.md": "Changes", **files}.items():
                path = root / name
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text(text, encoding="utf-8")
            rules = policy if policy is not None else {
                "version": 1,
                "terms": [{"id": "private-name", "sha256": hashlib.sha256(b"hiddenproduct").hexdigest()}],
            }
            policy_path = root / "policy.json"
            policy_path.write_text(json.dumps(rules), encoding="utf-8")
            return subprocess.run([sys.executable, str(CHECKER), "--root", str(root),
                                   "--policy", str(policy_path)], text=True, capture_output=True)

    def test_clean_copy_and_partial_word_are_allowed(self):
        result = self.check({"docs/nested/guide.md": "in-process; optional S3-compatible floor; hiddenproducts"})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_all_public_paths_and_markdown_regions_are_checked(self):
        for path in ["README.md", "CHANGELOG.md", "docs/nested/guide.md", "docs/design.org", "docs/example.html"]:
            for text in ["HiddenProduct", "hiddenproduct_adapter", "https://example.org/hiddenproduct",
                         "```\nHIDDENPRODUCT\n```", "<!-- HiddenProduct -->", "`hiddenproduct`"]:
                with self.subTest(path=path, text=text):
                    result = self.check({path: text})
                    self.assertEqual(result.returncode, 1, result.stderr)
                    line = 2 if text.startswith("```") else 1
                    self.assertIn(f"{path}:{line}", result.stdout)
                    self.assertIn("private-name", result.stdout)
                    self.assertNotIn("hiddenproduct", result.stdout.casefold())

    def test_non_public_research_is_outside_the_scan(self):
        result = self.check({"benchmark-results/record.txt": "hiddenproduct"})
        self.assertEqual(result.returncode, 0, result.stderr)

    def test_missing_required_document_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            result = subprocess.run([sys.executable, str(CHECKER), "--root", tmp],
                                    text=True, capture_output=True)
            self.assertNotEqual(result.returncode, 0)

    def test_invalid_or_empty_policy_fails(self):
        for policy in [{}, {"version": 2, "terms": []}, {"version": 1, "terms": []},
                       {"version": 1, "terms": [{"id": "rule", "sha256": "bad"}]}]:
            with self.subTest(policy=policy):
                result = self.check({}, policy)
                self.assertEqual(result.returncode, 2)
                self.assertIn("policy", result.stderr)

    def test_duplicate_policy_rules_fail(self):
        entry = {"id": "rule", "sha256": hashlib.sha256(b"fixture").hexdigest()}
        result = self.check({}, {"version": 1, "terms": [entry, entry]})
        self.assertEqual(result.returncode, 2)

    def test_unicode_compatibility_form_cannot_bypass_policy(self):
        result = self.check({"docs/guide.md": "ＨｉｄｄｅｎＰｒｏｄｕｃｔ"})
        self.assertEqual(result.returncode, 1, result.stderr)

    def test_changelog_fragments_are_checked(self):
        result = self.check({"changelog.d/723-ids.md": "- Adds HiddenProduct support.\n"})
        self.assertEqual(result.returncode, 1, result.stderr)
        self.assertIn("changelog.d/723-ids.md:1", result.stdout)
        self.assertEqual(self.check({"changelog.d/723-ids.md": "- Adds support.\n"}).returncode, 0)

    def test_unreadable_text_or_external_symlink_fails_closed(self):
        for kind in ["invalid-utf8", "symlink", "missing-docs"]:
            with self.subTest(kind=kind), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                (root / "README.md").write_text("Library")
                (root / "CHANGELOG.md").write_text("Changes")
                if kind != "missing-docs":
                    (root / "docs").mkdir()
                    if kind == "invalid-utf8":
                        (root / "docs/guide.md").write_bytes(b"\xff")
                    else:
                        (root / "docs/guide.md").symlink_to(root / "README.md")
                result = subprocess.run([sys.executable, str(CHECKER), "--root", str(root)],
                                        text=True, capture_output=True)
                self.assertEqual(result.returncode, 2)


if __name__ == "__main__":
    unittest.main()
