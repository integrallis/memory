"""A green upload or a lone POM must never qualify a release."""
import contextlib
import io
import json
from pathlib import Path
import tempfile
import unittest
import urllib.error

from verify_publication import SUFFIXES, await_published, staged_artifacts, verify_central, await_central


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
        self.module = self.directory / "memory-api-0.1.0.module"
        self.module.write_text(json.dumps({"component": {"group": "com.integrallis", "module": "memory-api", "version": "0.1.0"}, "variants": []}))

    def test_requires_all_artifact_types(self):
        self.assertEqual(5, len(staged_artifacts(self.manifest, self.staging)))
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

    def test_rejects_empty_manifest(self):
        self.manifest.write_text("[]")
        with self.assertRaisesRegex(ValueError, "empty"):
            staged_artifacts(self.manifest, self.staging)

    def test_rejects_snapshot_dependencies(self):
        self.pom.write_text(self.pom.read_text().replace("</project>", "<dependencies><dependency><version>1.0-SNAPSHOT</version></dependency></dependencies></project>"))
        with self.assertRaisesRegex(ValueError, "snapshot dependency"):
            staged_artifacts(self.manifest, self.staging)

    def test_metadata_referenced_fixture_must_exist_and_is_verified(self):
        metadata = json.loads(self.module.read_text())
        fixture = self.directory / "memory-api-0.1.0-test-fixtures.jar"
        metadata["variants"] = [{"files": [{"name": fixture.name, "url": fixture.name}]}]
        self.module.write_text(json.dumps(metadata))
        with self.assertRaisesRegex(ValueError, "metadata references"):
            staged_artifacts(self.manifest, self.staging)
        fixture.write_bytes(b"test fixture")
        files = staged_artifacts(self.manifest, self.staging)
        self.assertEqual(6, len(files))
        self.assertIn(fixture, [path for _, path in files])

    def test_sync_deadline_covers_successful_reads_and_retries(self):
        files = staged_artifacts(self.manifest, self.staging)
        now = [0.0]
        def slow_read(url, timeout):
            self.assertLessEqual(timeout, 5)
            now[0] += 6
            return files[0][1].read_bytes()
        with self.assertRaisesRegex(ValueError, "deadline"):
            await_central(files, read=slow_read, clock=lambda: now[0], budget=5)
        now[0] = 0
        def missing(url, timeout):
            raise urllib.error.HTTPError(url, 404, "not yet synchronized", {}, None)
        with self.assertRaisesRegex(ValueError, "deadline"):
            await_central(files, read=missing, clock=lambda: now[0], sleep=lambda seconds: now.__setitem__(0, now[0] + seconds), budget=5)
        def unauthorized(url, timeout):
            raise urllib.error.HTTPError(url, 401, "denied", {}, None)
        with self.assertRaisesRegex(ValueError, "HTTP 401"):
            await_central(files, read=unauthorized)

    def test_missing_signature_rejects_matching_bytes(self):
        files = staged_artifacts(self.manifest, self.staging)
        def read(url):
            return b"not a signature" if url.endswith(".asc") else files[0][1].read_bytes()
        with self.assertRaisesRegex(ValueError, "signature"):
            verify_central(files, read)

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
        self.assertEqual(5, len(verify_central(files, read)))
        payloads[files[-1][0]] = b"wrong bytes"
        with self.assertRaisesRegex(ValueError, "differ from staging"):
            verify_central(files, read)


if __name__ == "__main__":
    unittest.main()
