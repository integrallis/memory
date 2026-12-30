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
"""Install/test/uninstall real native candidates on disposable GitHub Actions runners.

Public manifests remain unchanged. Only download transport is replaced in test copies, with a
loopback server holding the exact native artifacts. No release, tap or bucket is published.
"""
import argparse
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys
import tempfile
import threading
from fixture import prepare, localize


def run(command, env, *, check=True):
    result = subprocess.run([str(x) for x in command], env=env, text=True,
                            capture_output=True, timeout=300)
    print(result.stdout, flush=True)
    print(result.stderr, file=sys.stderr, flush=True)
    if check and result.returncode:
        raise RuntimeError(f'{command[0]} {command[1]} exited {result.returncode}')
    return result


def failed_hash(result, phrases):
    if isinstance(phrases, str):
        phrases = (phrases,)
    output = (result.stdout + result.stderr).lower()
    if result.returncode == 0 or not any(phrase in output for phrase in phrases):
        raise RuntimeError('negative control did not refuse the incorrect checksum for its expected reason')


def check_command(executable, store, env):
    version = run([executable, '--version'], env).stdout.strip()
    if 'memory' not in version.lower():
        raise RuntimeError('installed command did not identify itself')
    config = run([executable, '--store', store, 'config', '-o', 'json'], env)
    value = json.loads(config.stdout)
    if value.get('v') != 1:
        raise RuntimeError('installed config command did not return the versioned CLI document')
    return version


def homebrew(local, root, env):
    env = env | {'HOMEBREW_NO_AUTO_UPDATE': '1', 'HOMEBREW_NO_ANALYTICS': '1',
                 'HOMEBREW_NO_INSTALL_CLEANUP': '1', 'HOMEBREW_NO_ENV_HINTS': '1'}
    if run(['brew', 'list', '--versions', 'memory'], env, check=False).stdout.strip():
        raise RuntimeError('refusing to replace a pre-existing Memory package')
    tap = 'memory-qualification/candidate'
    source = root / 'tap'
    (source / 'Formula').mkdir(parents=True)
    correct = (local / 'memory.rb').read_text()
    bad = re.sub(r'sha256 "[a-f0-9]{64}"', 'sha256 "' + '0' * 64 + '"', correct)
    (source / 'Formula/memory.rb').write_text(bad)
    run(['git', 'init', source], env)
    run(['git', '-C', source, 'add', '.'], env)
    run(['git', '-C', source, '-c', 'user.name=Memory package CI', '-c',
         'user.email=ci@example.invalid', 'commit', '-m', 'Candidate package fixture'], env)
    run(['brew', 'tap', tap, source], env)
    name = tap + '/memory'
    try:
        failed_hash(run(['brew', 'install', '--formula', name], env, check=False),
                    ('sha-256 mismatch', 'reports different checksum:'))
        if run(['brew', 'list', '--versions', name], env, check=False).stdout.strip():
            raise RuntimeError('Homebrew installed the checksum-invalid candidate')
        installed_tap = Path(run(['brew', '--repo', tap], env).stdout.strip())
        (installed_tap / 'Formula/memory.rb').write_text(correct)
        run(['brew', 'install', '--formula', name], env)
        run(['brew', 'test', name], env)
        prefix = Path(run(['brew', '--prefix', name], env).stdout.strip())
        version = check_command(prefix / 'bin/memory', root / 'store', env)
        run(['brew', 'uninstall', '--formula', name], env)
        if run(['brew', 'list', '--versions', name], env, check=False).stdout.strip():
            raise RuntimeError('Homebrew uninstall left Memory installed')
        return version
    finally:
        # Runner-only temporary tap; never the user's public tap.
        run(['brew', 'uninstall', '--formula', name], env, check=False)
        run(['brew', 'untap', tap], env)


def require_scoop_not_installed(root):
    # Scoop downloads into apps/<name>/<version> BEFORE verifying the hash. Those bytes
    # alone do not establish an installation. The pinned installer creates current, shims
    # and installed metadata only after Invoke-ScoopDownload has accepted the checksum.
    app = root / 'scoop/apps/memory'
    current = app / 'current'
    if (current.exists() or current.is_symlink()
            or list((root / 'scoop/shims').glob('memory.*'))
            or list(app.glob('*/install.json')) or list(app.glob('*/manifest.json'))):
        raise RuntimeError('Scoop installed the checksum-invalid candidate')


def scoop(local, root, checkout, env):
    env = env | {'SCOOP': str(root / 'scoop'), 'SCOOP_GLOBAL': str(root / 'scoop-global'),
                 'SCOOP_CACHE': str(root / 'scoop-cache'), 'XDG_CONFIG_HOME': str(root / 'config')}
    checkout = checkout.resolve()
    revision = run(['git', '-C', checkout, 'rev-parse', 'HEAD'], env).stdout.strip()
    if revision != 'fdd8f6a77e42e9650a53b0a6f033b92f263e6dc5':
        raise RuntimeError('Scoop checkout does not match the qualified revision')
    # Scoop locates its bundled shim executables through apps/scoop/current.
    runtime = root / 'scoop/apps/scoop/current'
    shutil.copytree(checkout, runtime)
    (root / 'scoop/shims').mkdir(parents=True)
    (root / 'scoop/buckets').mkdir(parents=True)
    # -File scoop.ps1 loses a nested install script's exit code. Preserve it at this boundary.
    script = Path(__file__).with_name('invoke-scoop.ps1').resolve()
    command = ['pwsh', '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', script]
    manifest = local / 'memory.json'
    correct = manifest.read_text()
    bad = json.loads(correct)
    bad['architecture']['64bit']['hash'] = '0' * 64
    manifest.write_text(json.dumps(bad))
    try:
        failed_hash(run(command + ['install', '--no-update-scoop', '--independent', manifest], env,
                        check=False), 'hash check failed')
        require_scoop_not_installed(root)
        run(command + ['uninstall', 'memory'], env, check=False)
        manifest.write_text(correct)
        run(command + ['install', '--no-update-scoop', '--independent', manifest], env)
        shim = root / 'scoop/shims/memory.exe'
        if not shim.is_file():
            raise RuntimeError('Scoop did not install the command shim')
        version = check_command(shim, root / 'store', env)
        run(command + ['uninstall', 'memory'], env)
        if shim.exists() or (root / 'scoop/apps/memory/current/memory.exe').exists():
            raise RuntimeError('Scoop uninstall left Memory installed')
        return version
    finally:
        run(command + ['uninstall', 'memory'], env, check=False)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--manager', choices=['homebrew', 'scoop'], required=True)
    parser.add_argument('--built', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    parser.add_argument('--tag', default='v0.0.0')
    parser.add_argument('--scoop', type=Path)
    args = parser.parse_args()
    if os.environ.get('GITHUB_ACTIONS') != 'true':
        raise SystemExit('real package installation is restricted to disposable GitHub Actions runners')
    if args.manager == 'homebrew' and (sys.platform != 'darwin' or os.uname().machine != 'arm64'):
        raise SystemExit('Homebrew qualification requires an Apple Silicon runner')
    if args.manager == 'scoop' and (sys.platform != 'win32' or args.scoop is None):
        raise SystemExit('Scoop qualification requires Windows and its pinned checkout')
    assets, original = prepare(args.built, args.out, args.tag)
    server = ThreadingHTTPServer(('127.0.0.1', 0), partial(SimpleHTTPRequestHandler, directory=str(assets)))
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        local = localize(original, args.out / 'local-manifests', args.tag,
                         f'http://127.0.0.1:{server.server_port}')
        with tempfile.TemporaryDirectory(prefix='memory-package-') as directory:
            root = Path(directory)
            env = dict(os.environ) | {'MEMORY_HOME': str(root / 'memory-home')}
            version = (homebrew(local, root, env) if args.manager == 'homebrew'
                       else scoop(local, root, args.scoop, env))
        (args.out / 'qualification.json').write_text(json.dumps({
            'manager': args.manager, 'sourceCommit': os.environ.get('GITHUB_SHA'),
            'tagUsedForTemplate': args.tag, 'installedVersion': version,
            'checksumRefusal': True, 'install': True, 'config': True, 'uninstall': True,
            'scope': 'native candidate over loopback; no public package publication'
        }, indent=2) + '\n')
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)


if __name__ == '__main__': main()
