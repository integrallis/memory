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
"""Fill the Homebrew formula and Scoop manifest templates for a release (#615).

    python3 packaging/render_templates.py TAG CHECKSUMS_TXT OUT_DIR

TAG is a final release tag (v1.2.3; a pre-release is refused), CHECKSUMS_TXT the release's checksums.txt (the native-image
workflow's release-assets job writes it), and OUT_DIR receives memory.rb and memory.json.

Placeholders: ${TAG} (v1.2.3), ${VERSION} (1.2.3, which Scoop wants), and ${SHA256_<LABEL>} with
the label upper-cased and dashes as underscores (SHA256_DARWIN_AARCH64). Every placeholder must be
filled, and every checksum must come from CHECKSUMS_TXT: a missing asset stops the render.

Nothing in the release calls this yet: only packaging/test/test_templates.py runs it. Publishing the
formula and the manifest is #405 (integrallis/tap) and #406 (integrallis/scoop-bucket).
"""
import re
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
TEMPLATES = {
    HERE / "homebrew" / "memory.rb.template": "memory.rb",
    HERE / "scoop" / "memory.json.template": "memory.json",
}
LABELS = {"darwin-aarch64": "", "windows-x86_64": ".exe"}


def checksums_of(path):
    sums = {}
    for line in Path(path).read_text().splitlines():
        parts = line.split()
        if len(parts) == 2:
            sums[parts[1].lstrip("*")] = parts[0]
    return sums


def render(tag, checksums, out_dir):
    # A final release only: Scoop's checkver follows GitHub's latest release, and a pre-release
    # suffix would reach the manifest's version, which Scoop does not order as semver.
    if not re.fullmatch(r"v\d+\.\d+\.\d+", tag):
        sys.exit(f"render_templates: the tag must be a final release v<major>.<minor>.<patch>, got {tag!r}")
    sums = checksums_of(checksums)
    values = {"TAG": tag, "VERSION": tag[1:]}
    for label, ext in LABELS.items():
        asset = f"memory-{tag}-{label}{ext}"
        if asset not in sums:
            sys.exit(f"render_templates: {checksums} lists no {asset}")
        if not re.fullmatch(r"[0-9a-f]{64}", sums[asset].lower()):
            sys.exit(f"render_templates: {checksums} gives {asset} a checksum that is not SHA-256 hex")
        values["SHA256_" + label.upper().replace("-", "_")] = sums[asset].lower()
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    for template, name in TEMPLATES.items():
        text = template.read_text()
        filled = re.sub(r"\$\{([A-Z0-9_]+)\}", lambda m: values.get(m.group(1), m.group(0)), text)
        left = sorted(set(re.findall(r"\$\{([A-Z0-9_]+)\}", filled)))
        if left:
            sys.exit(f"render_templates: {template.name} has unfilled placeholders: {', '.join(left)}")
        (out / name).write_text(filled)


if __name__ == "__main__":
    if len(sys.argv) != 4:
        sys.exit(__doc__)
    render(sys.argv[1], sys.argv[2], sys.argv[3])
