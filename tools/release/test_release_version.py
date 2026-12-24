"""Release tags must select the actual JAR version and never publish a branch or snapshot."""
import unittest

from release_version import container_version, release_version


class ReleaseVersionTest(unittest.TestCase):
    def test_tag_selects_unprefixed_jar_version(self):
        self.assertEqual("0.1.0", container_version("tag", "v0.1.0", "0.1.0"))

    def test_main_uses_declared_version(self):
        self.assertEqual("0.0.1-SNAPSHOT", container_version("branch", "main", "0.0.1-SNAPSHOT"))
        self.assertEqual("0.1.0", container_version("branch", "main", "0.1.0"))

    def test_tag_mismatch_or_invalid_version_refused(self):
        for tag in ("v0.1.1", "v0.1.0-SNAPSHOT", "0.1.0", "v../../escape"):
            with self.subTest(tag=tag), self.assertRaises(ValueError):
                container_version("tag", tag, "0.1.0")

    def test_live_requires_matching_release_tag(self):
        self.assertEqual("0.1.0", release_version("tag", "v0.1.0", "0.1.0", "", False))
        for ref_type, ref, declared, requested in (
            ("branch", "main", "0.1.0", ""),
            ("tag", "v0.1.0", "0.0.1-SNAPSHOT", ""),
            ("tag", "v0.1.0", "0.1.0", "0.1.1"),
            ("tag", "v0.1.0-SNAPSHOT", "0.1.0-SNAPSHOT", ""),
        ):
            with self.subTest(ref=ref, declared=declared), self.assertRaises(ValueError):
                release_version(ref_type, ref, declared, requested, False)

    def test_dry_run_can_stage_candidate_without_changing_checkout(self):
        self.assertEqual("0.1.0", release_version("branch", "candidate", "0.0.1-SNAPSHOT", "0.1.0", True))
        self.assertEqual("0.1.0", release_version("branch", "main", "0.1.0", "", True))
        for invalid in ("0.1.0-SNAPSHOT", "v0.1.0", "../../elsewhere", "0.1.0\nother", ""):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                release_version("branch", "main", "0.0.1-SNAPSHOT", invalid, True)


if __name__ == "__main__":
    unittest.main()
