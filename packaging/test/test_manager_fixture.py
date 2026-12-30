#!/usr/bin/env python3
# Copyright 2026 Integrallis Software, LLC
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     https://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.
"""Candidate package bytes and transport controls; real installers run in native CI."""
import hashlib
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'managers'))
from fixture import prepare, localize


class PackageFixtureTest(unittest.TestCase):
    def test_real_candidate_bytes_determine_both_checksums_and_asset_names(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            built = self.artifacts(root)
            assets, original = prepare(built, root / 'stage', 'v1.2.3')
            formula = (original / 'memory.rb').read_text()
            manifest = json.loads((original / 'memory.json').read_text())
            self.assertIn(hashlib.sha256(b'mac binary').hexdigest(), formula)
            self.assertEqual(manifest['architecture']['64bit']['hash'], hashlib.sha256(b'windows binary').hexdigest())
            self.assertEqual((assets / 'memory-v1.2.3-darwin-aarch64').read_bytes(), b'mac binary')
            self.assertEqual((assets / 'memory-v1.2.3-windows-x86_64.exe').read_bytes(), b'windows binary')
            original_bytes = {p.name: p.read_bytes() for p in original.iterdir()}
            local = localize(original, root / 'local', 'v1.2.3', 'http://127.0.0.1:12345')
            self.assertIn('http://127.0.0.1:12345/memory-v1.2.3-darwin-aarch64', (local / 'memory.rb').read_text())
            candidate = json.loads((local / 'memory.json').read_text())
            self.assertEqual(candidate['architecture']['64bit']['url'], 'http://127.0.0.1:12345/memory-v1.2.3-windows-x86_64.exe#/memory.exe')
            self.assertEqual(candidate['architecture']['64bit']['hash'], manifest['architecture']['64bit']['hash'])
            self.assertEqual(original_bytes, {p.name: p.read_bytes() for p in original.iterdir()})

    def test_missing_candidate_fails_without_substituting_a_hash(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            built = self.artifacts(root)
            (built / 'memory-windows-x86_64/memory.exe').unlink()
            with self.assertRaises(FileNotFoundError): prepare(built, root / 'stage', 'v1.2.3')

    def test_test_transport_must_be_loopback_and_expected_release_urls_must_match(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _, original = prepare(self.artifacts(root), root / 'stage', 'v1.2.3')
            for base in ['https://example.com', 'http://127.0.0.1:12345/path', 'http://user@127.0.0.1:12345', 'http://127.0.0.1:12345#fragment']:
                with self.subTest(base=base), self.assertRaises(ValueError):
                    localize(original, root / 'bad', 'v1.2.3', base)
            formula = original / 'memory.rb'
            formula.write_text(formula.read_text().replace('releases/download', 'wrong/download'))
            with self.assertRaises(ValueError): localize(original, root / 'wrong', 'v1.2.3', 'http://127.0.0.1:12345')

    def test_invalid_tag_cannot_write_candidate_paths(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            built = self.artifacts(root)
            with self.assertRaises(ValueError): prepare(built, root / 'stage', '../outside')
            self.assertFalse((root / 'stage').exists())

    def test_a_failed_command_is_not_evidence_of_a_checksum_refusal(self):
        from smoke import failed_hash
        from subprocess import CompletedProcess
        for result in [CompletedProcess([], 0, 'SHA-256 mismatch', ''),
                       CompletedProcess([], 1, '', 'network unavailable')]:
            with self.assertRaises(RuntimeError): failed_hash(result, 'sha-256 mismatch')
        failed_hash(CompletedProcess([], 1, '', 'SHA-256 mismatch'), 'sha-256 mismatch')

    def test_homebrew_current_checksum_diagnostic_is_still_a_required_failure(self):
        from smoke import failed_hash
        from subprocess import CompletedProcess
        messages = ('sha-256 mismatch', 'reports different checksum:')
        failed_hash(CompletedProcess([], 1, '', 'Formula memory reports different checksum: 0000'), messages)
        for result in [CompletedProcess([], 0, '', 'Formula memory reports different checksum: 0000'),
                       CompletedProcess([], 1, '', 'network unavailable')]:
            with self.assertRaises(RuntimeError): failed_hash(result, messages)

    def test_powershell_wrapper_propagates_a_nested_script_failure(self):
        import os
        import shutil
        import subprocess
        powershell = shutil.which('pwsh')
        if not powershell:
            self.skipTest('PowerShell is exercised on the Windows package runner')
        wrapper = Path(__file__).resolve().parents[1] / 'managers/invoke-scoop.ps1'
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            scripts = root / 'apps/scoop/current/bin'
            scripts.mkdir(parents=True)
            (scripts / 'scoop.ps1').write_text('& "$PSScriptRoot/child.ps1" @args\n')
            (scripts / 'child.ps1').write_text('if ($args[0] -eq "fail") { exit 17 }; exit 0\n')
            for arg, code in [('fail', 17), ('pass', 0)]:
                result = subprocess.run([powershell, '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', str(wrapper), arg],
                                        env=dict(os.environ) | {'SCOOP': str(root)}, capture_output=True)
                self.assertEqual(result.returncode, code, result.stderr.decode(errors='replace'))

    def test_rejected_scoop_download_is_not_an_installed_application(self):
        from smoke import require_scoop_not_installed
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            downloaded = root / 'scoop/apps/memory/0.0.0/memory.exe'
            downloaded.parent.mkdir(parents=True)
            downloaded.write_bytes(b'downloaded bytes awaiting hash verification')
            require_scoop_not_installed(root)
            for marker in ['scoop/apps/memory/current', 'scoop/shims/memory.exe',
                           'scoop/shims/memory.ps1', 'scoop/apps/memory/0.0.0/install.json',
                           'scoop/apps/memory/0.0.0/manifest.json']:
                path = root / marker
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text('installed')
                with self.subTest(marker=marker), self.assertRaises(RuntimeError):
                    require_scoop_not_installed(root)
                path.unlink()

    def artifacts(self, root):
        built = root / 'built'
        for label, name, data in [('darwin-aarch64', 'memory', b'mac binary'), ('windows-x86_64', 'memory.exe', b'windows binary')]:
            path = built / ('memory-' + label) / name
            path.parent.mkdir(parents=True)
            path.write_bytes(data)
        return built


if __name__ == '__main__': unittest.main()
