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
"""Render actual candidate checksums, retaining public manifests beside loopback test copies."""
import hashlib
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import render_templates


def prepare(built, out, tag):
    if not re.fullmatch(r'v[0-9]+\.[0-9]+\.[0-9]+', tag):
        raise ValueError('candidate tag must be a final numeric version')
    assets = out / 'assets'
    assets.mkdir(parents=True)
    checksums = []
    for label, ext in render_templates.LABELS.items():
        source = built / ('memory-' + label) / ('memory' + ext)
        data = source.read_bytes()
        if not data:
            raise ValueError('empty native candidate: ' + label)
        name = f'memory-{tag}-{label}{ext}'
        (assets / name).write_bytes(data)
        checksums.append(hashlib.sha256(data).hexdigest() + '  ' + name)
    sums = out / 'checksums.txt'
    sums.write_text('\n'.join(checksums) + '\n')
    original = out / 'public-manifests'
    render_templates.render(tag, sums, original)
    return assets, original


def localize(original, target, tag, base):
    url = urlsplit(base)
    if (url.scheme != 'http' or url.hostname != '127.0.0.1' or not url.port
            or url.username or url.password or url.path or url.query or url.fragment):
        raise ValueError('candidate transport must be an explicit loopback HTTP port')
    public = f'https://github.com/integrallis/memory/releases/download/{tag}'
    formula = (original / 'memory.rb').read_text()
    expected = f'url "{public}/memory-{tag}-darwin-aarch64"'
    if formula.count(expected) != 1:
        raise ValueError('formula download no longer matches the release asset')
    manifest = json.loads((original / 'memory.json').read_text())
    arch = manifest['architecture']['64bit']
    expected_url = f'{public}/memory-{tag}-windows-x86_64.exe#/memory.exe'
    if arch['url'] != expected_url:
        raise ValueError('Scoop download no longer matches the release asset')
    target.mkdir(parents=True)
    formula = formula.replace(expected, expected.replace(public, base))
    arch['url'] = expected_url.replace(public, base)
    (target / 'memory.rb').write_text(formula)
    (target / 'memory.json').write_text(json.dumps(manifest, indent=2) + '\n')
    return target
