"""A green upload or a lone POM must never qualify a release."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest

from verify_publication import SUFFIXES, await_published, staged_artifacts, verify_central


class PublicationTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.staging = self.root / "staging"
        self.manifest = self.root / "publications.json"
        self.manifest.write_text(json.dumps([{"groupId": "com.integrallis", "artifactId": "memory-api", "version": "0.1.0"}]))
        self.directory = self.staging / "com/integrallis/memory-api/0.1.0"
        self.directory.mkdir(parents=True)
        for suffix in SUFFIXES:
            (self.directory / ("memory-api-0.1.0" + suffix)).write_bytes(b"fixture artifact")
        self.pom = self.directory / "memory-api-0.1.0.pom"
        self.pom.write_text('<project xmlns="http://maven.apache.org/POM/4.0.0"><groupId>com.integrallis</groupId><artifactId>memory-api</artifactId><version>0.1.0</version></project>')

    def test_requires_all_artifact_types(self):
        self.assertEqual(4, len(staged_artifacts(self.manifest, self.staging)))
        (self.directory / "memory-api-0.1.0-sources.jar").unlink()
        with self.assertRaisesRegex(ValueError, "missing or empty"):
            staged_artifacts(self.manifest, self.staging)

    def test_rejects_stale_extra_publication(self):
        other = self.directory.parent / "0.0.9"
        other.mkdir()
        (other / "memory-api-0.0.9.pom").write_text(self.pom.read_text())
        with self.assertRaisesRegex(ValueError, "stale"):
            staged_artifacts(self.manifest, self.staging)

    def test_rejects_wrong_pom_version(self):
        self.pom.write_text(self.pom.read_text().replace("<version>0.1.0", "<version>0.2.0"))
        with self.assertRaisesRegex(ValueError, "coordinate mismatch"):
            staged_artifacts(self.manifest, self.staging)

    def test_validation_is_not_publication(self):
        with contextlib.redirect_stdout(io.StringIO()):
            with self.assertRaisesRegex(ValueError, "deadline"):
                await_published("12345678-1234-1234-1234-123456789abc", "fake", read=lambda *_: b'{"deploymentState":"VALIDATED"}', sleep=lambda _: None, attempts=2)
            for state in ("FAILED", "unexpected", None):
                with self.subTest(state=state), self.assertRaises(ValueError):
                    await_published("12345678-1234-1234-1234-123456789abc", "fake", read=lambda *_: json.dumps({"deploymentState": state}), attempts=1)

    def test_waits_for_published_and_checks_every_byte(self):
        states = iter(("PENDING", "PUBLISHING", "PUBLISHED"))
        with contextlib.redirect_stdout(io.StringIO()):
            await_published("12345678-1234-1234-1234-123456789abc", "fake", read=lambda *_: json.dumps({"deploymentState": next(states)}), sleep=lambda _: None)
        files = staged_artifacts(self.manifest, self.staging)
        payloads = {relative: path.read_bytes() for relative, path in files}
        def read(url):
            relative = url.split("/maven2/", 1)[1]
            return b"-----BEGIN PGP SIGNATURE-----\nfixture" if relative.endswith(".asc") else payloads[relative]
        self.assertEqual(4, len(verify_central(files, read)))
        payloads[files[-1][0]] = b"wrong bytes"
        with self.assertRaisesRegex(ValueError, "differ from staging"):
            verify_central(files, read)


if __name__ == "__main__":
    unittest.main()
