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
"""The Homebrew formula and Scoop manifest install the asset the release publishes, as `memory` (#615).

The asset names are read from the native-image workflow's release-assets job, so a change to the
naming there fails these tests rather than shipping packages that download one name and install
another.
"""
import json
import re
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "packaging"))

import render_templates  # noqa: E402

WORKFLOW = ROOT / ".github" / "workflows" / "native-image.yml"
TAG = "v1.2.3"
CHECKSUMS = {
    "memory-v1.2.3-linux-x86_64": "1" * 64,
    "memory-v1.2.3-darwin-aarch64": "2" * 64,
    "memory-v1.2.3-windows-x86_64.exe": "3" * 64,
}


def published_asset(tag, label):
    """The asset name release-assets writes for a label, read from the workflow itself."""
    text = WORKFLOW.read_text()
    labels = re.search(r"for label in ([a-z0-9_ -]+); do", text)
    assert labels, "release-assets no longer loops over labels"
    assert label in labels.group(1).split(), f"release-assets does not publish {label}"
    pattern = re.search(r'assets/(memory-\$TAG-\$label\$ext)"', text)
    assert pattern, "release-assets no longer names assets memory-$TAG-$label$ext"
    return (
        pattern.group(1)
        .replace("$TAG", tag)
        .replace("$label", label)
        .replace("$ext", workflow_suffix(text, label)))


def workflow_suffix(text, label):
    """The $ext release-assets gives a label: "" unless the workflow sets it for that label."""
    default = re.search(r'\bext="([^"]*)";', text)
    assert default, "release-assets no longer sets a default $ext"
    special = dict(re.findall(r'\[ "\$label" = ([a-z0-9_-]+) \] && ext="([^"]*)"', text))
    return special.get(label, default.group(1))


class RenderedPackages(unittest.TestCase):
    def setUp(self):
        self.out = Path(tempfile.mkdtemp())
        checksums = self.out / "checksums.txt"
        checksums.write_text("".join(f"{sha}  {name}\n" for name, sha in CHECKSUMS.items()))
        render_templates.render(TAG, checksums, self.out)
        self.formula = (self.out / "memory.rb").read_text()
        self.manifest = json.loads((self.out / "memory.json").read_text())

    def test_the_formula_downloads_the_published_mac_asset_and_installs_it_as_memory(self):
        asset = published_asset(TAG, "darwin-aarch64")
        urls = re.findall(r'url "([^"]+)"', self.formula)
        self.assertEqual(
            urls, [f"https://github.com/integrallis/memory/releases/download/{TAG}/{asset}"])
        self.assertIn(f'bin.install "{asset}" => "memory"', self.formula)
        self.assertIn(f'sha256 "{CHECKSUMS[asset]}"', self.formula)
        self.assertNotIn("${", self.formula, "a placeholder was left unfilled")
        ruby = subprocess.run(["ruby", "-c", str(self.out / "memory.rb")], capture_output=True, text=True)
        self.assertEqual(ruby.returncode, 0, ruby.stderr)

    def test_the_manifest_downloads_the_published_windows_asset_and_installs_it_as_memory(self):
        asset = published_asset(TAG, "windows-x86_64")
        arch = self.manifest["architecture"]["64bit"]
        url, _, renamed = arch["url"].partition("#/")
        self.assertEqual(url, f"https://github.com/integrallis/memory/releases/download/{TAG}/{asset}")
        self.assertEqual(renamed, "memory.exe", "Scoop must save the download as memory.exe")
        self.assertEqual(self.manifest["bin"], "memory.exe")
        self.assertEqual(arch["hash"], CHECKSUMS[asset])
        self.assertEqual(self.manifest["version"], "1.2.3", "Scoop versions carry no v")

    def test_the_manifests_autoupdate_url_is_the_v_prefixed_asset_for_the_new_version(self):
        # Scoop's checkver strips the tag's v into $version; the asset name keeps it.
        auto = self.manifest["autoupdate"]["architecture"]["64bit"]
        url, _, renamed = auto["url"].replace("$version", "4.5.6").partition("#/")
        self.assertEqual(
            url,
            "https://github.com/integrallis/memory/releases/download/v4.5.6/"
            + published_asset("v4.5.6", "windows-x86_64"))
        self.assertEqual(renamed, "memory.exe")
        self.assertEqual(
            auto["hash"]["url"].replace("$version", "4.5.6"),
            "https://github.com/integrallis/memory/releases/download/v4.5.6/checksums.txt")
        # The hash is the one checksums.txt lists for that exact asset, not the first line's.
        regex = auto["hash"]["regex"].replace("$version", "4.5.6")
        listing = "".join(
            f"{c * 64}  {published_asset('v4.5.6', label)}\n"
            for c, label in (("a", "linux-x86_64"), ("b", "windows-x86_64"), ("c", "darwin-aarch64")))
        self.assertEqual(re.search(regex, listing).group(1), "b" * 64)

    def test_a_checksums_file_missing_an_asset_is_refused(self):
        partial = self.out / "partial.txt"
        partial.write_text(f"{'1' * 64}  memory-v1.2.3-linux-x86_64\n")
        with self.assertRaises(SystemExit):
            render_templates.render(TAG, partial, Path(tempfile.mkdtemp()))

    def test_a_checksum_that_is_not_64_hex_digits_is_refused(self):
        bad = self.out / "bad.txt"
        bad.write_text("".join(
            f"{'z' * 64 if name.endswith('.exe') else sha}  {name}\n" for name, sha in CHECKSUMS.items()))
        with self.assertRaises(SystemExit):
            render_templates.render(TAG, bad, Path(tempfile.mkdtemp()))

    def test_a_pre_release_tag_is_refused(self):
        # Scoop's checkver reads the latest GitHub release and its version parser does not order
        # pre-releases; a manifest is only rendered for a final release.
        pre = self.out / "pre.txt"
        pre.write_text("".join(
            f"{sha}  {name.replace('v1.2.3', 'v1.2.3-rc.1')}\n" for name, sha in CHECKSUMS.items()))
        with self.assertRaises(SystemExit):
            render_templates.render("v1.2.3-rc.1", pre, Path(tempfile.mkdtemp()))

    def test_a_tag_without_a_v_is_refused(self):
        with self.assertRaises(SystemExit):
            render_templates.render("1.2.3", self.out / "checksums.txt", Path(tempfile.mkdtemp()))


class PublishedNames(unittest.TestCase):
    def test_each_platform_has_the_name_the_packages_expect(self):
        text = WORKFLOW.read_text()
        self.assertEqual(published_asset(TAG, "linux-x86_64"), "memory-v1.2.3-linux-x86_64")
        self.assertEqual(published_asset(TAG, "darwin-aarch64"), "memory-v1.2.3-darwin-aarch64")
        self.assertEqual(published_asset(TAG, "windows-x86_64"), "memory-v1.2.3-windows-x86_64.exe")
        self.assertEqual(workflow_suffix(text, "windows-x86_64"), ".exe")


def vector_api_support(build_text, properties_texts=()):
    """The image's effective VectorAPISupport setting: "+", "-" or None when nothing sets it.

    Comments do not count, and the last setting wins, as on native-image's command line; Args in
    META-INF/native-image/**/native-image.properties come after the build's own buildArgs.
    """
    settings = []
    for line in build_text.splitlines():
        code = line.split("//", 1)[0]
        settings += re.findall(r'buildArgs\.add\("-H:([+-])VectorAPISupport"\)', code)
    for text in properties_texts:
        for line in text.splitlines():
            if not line.lstrip().startswith("#"):
                settings += re.findall(r"-H:([+-])VectorAPISupport\b", line)
    return settings[-1] if settings else None


def image_properties():
    root = ROOT / "memory-cli" / "src" / "main" / "resources" / "META-INF" / "native-image"
    return [p.read_text() for p in sorted(root.rglob("native-image.properties"))] if root.exists() else []


class ShippedAlone(unittest.TestCase):
    def test_the_flag_reader_takes_only_the_last_uncommented_setting(self):
        self.assertEqual(vector_api_support('buildArgs.add("-H:-VectorAPISupport")'), "-")
        self.assertIsNone(vector_api_support('// buildArgs.add("-H:-VectorAPISupport")'))
        self.assertEqual(
            vector_api_support(
                'buildArgs.add("-H:-VectorAPISupport")\nbuildArgs.add("-H:+VectorAPISupport")'),
            "+")
        self.assertEqual(
            vector_api_support(
                'buildArgs.add("-H:-VectorAPISupport")', ["Args = -H:+VectorAPISupport"]), "+")
        self.assertEqual(
            vector_api_support(
                'buildArgs.add("-H:-VectorAPISupport")', ["# Args = -H:+VectorAPISupport"]), "-")

    def test_the_image_ships_alone_only_while_its_vector_api_intrinsics_are_off(self):
        # The release ships the image without the jsvml/sleef library nativeCompile writes beside it
        # (packaging/native/README.md); that rests on the image being built with
        # -H:-VectorAPISupport. GraalVM also refuses SharedArenaSupport together with
        # VectorAPISupport (GR-65162), which the embedded store needs, so turning the intrinsics on
        # is a larger change than this flag: it must come with shipping the library.
        build = (ROOT / "memory-cli" / "build.gradle.kts").read_text()
        setting = vector_api_support(build, image_properties())
        if setting != "-":
            self.assertRegex(
                WORKFLOW.read_text(), r"jsvml|sleef",
                f"VectorAPISupport is {setting or 'unset (on by default from 25.1)'}"
                " and the release does not ship the vector math library")


if __name__ == "__main__":
    unittest.main()
