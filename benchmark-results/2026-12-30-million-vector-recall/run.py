"""Bounded full-corpus qualification on a standard GitHub-hosted Ubuntu runner."""
import importlib.util
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys
import time
import urllib.request
from datetime import datetime, timezone

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import gist_matrix
import million_vector_report

spec = importlib.util.spec_from_file_location('qualified_preflight', ROOT / 'benchmark-results/2026-12-30-recipe-rebuild/run.py')
preflight = importlib.util.module_from_spec(spec)
spec.loader.exec_module(preflight)


def write(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + '\n')


def main():
    out = Path(sys.argv[1]).resolve()
    out.mkdir(parents=True, exist_ok=False)
    if os.environ.get('GITHUB_ACTIONS') != 'true' or sys.platform != 'linux':
        raise SystemExit('published timing requires the named isolated Ubuntu workflow')
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT).strip():
        raise SystemExit('source must be committed and clean')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    deadline = time.monotonic() + 5.8 * 3600
    env = dict(os.environ)
    suppressed = [key for key in ['JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'] if env.pop(key, None) is not None]
    host = {'source': source, 'status': 'started', 'startedUtc': datetime.now(timezone.utc).isoformat(),
            'protocolSha256': gist_matrix.digest(HERE / 'PROTOCOL.md'),
            'sourceAmendmentSha256': gist_matrix.digest(HERE / 'AMENDMENT-source-mirror.md'),
            'zeroAmendmentSha256': gist_matrix.digest(HERE / 'AMENDMENT-native-zero-rows.md'),
            'capacityAmendmentSha256': gist_matrix.digest(HERE / 'AMENDMENT-runtime-capacity.md'),
            'dependencyAmendmentSha256': gist_matrix.digest(HERE / 'AMENDMENT-vectors-0.1.52.md'),
            'hardware': preflight.hardware(), 'suppressedLauncherVariableNames': suppressed,
            'workflowRun': os.environ.get('GITHUB_RUN_ID'), 'workflowAttempt': os.environ.get('GITHUB_RUN_ATTEMPT'),
            'instrumentSha256': {str(p.relative_to(ROOT)): gist_matrix.digest(p) for p in [
                Path(__file__), ROOT / 'memory-bench/harness/gist_matrix.py',
                ROOT / 'memory-bench/harness/million_vector_report.py',
                ROOT / 'benchmark-results/2026-12-30-recipe-rebuild/run.py']}}
    write(out / 'host.json', host)
    try:
        with (out / 'build.log').open('w') as log:
            subprocess.run(['./gradlew', ':memory-bench:test', '--tests', '*PublishedVector*Test',
                            ':memory-bench:classes', ':memory-bench:printProbeClasspath',
                            '-PreleasedArtifactsOnly=true', '--no-daemon', '--max-workers=2'],
                           cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=900)
        lines = (out / 'build.log').read_text().splitlines()
        candidates = [line.strip() for line in lines if '/memory-bench/build/classes/java/main' in line and os.pathsep in line]
        if len(candidates) != 1: raise ValueError('ambiguous runtime classpath')
        cp = candidates[0]
        runtime = {}
        for entry in cp.split(os.pathsep):
            path = Path(entry)
            if path.is_file(): runtime[path.name] = gist_matrix.digest(path)
            elif path.is_dir():
                for child in sorted(path.rglob('*')):
                    if child.is_file(): runtime[str(child.relative_to(ROOT))] = gist_matrix.digest(child)
        write(out / 'runtime.json', runtime)
        million_vector_report.verify_vectors_runtime(runtime)
        host['runtimeSha256'] = gist_matrix.digest(out / 'runtime.json')
        with (out / 'python-controls.log').open('w') as log:
            for pattern in ['test_gist_matrix.py', 'test_million_vector_report.py']:
                subprocess.run([sys.executable, '-m', 'unittest', 'discover', '-s', 'memory-bench/harness', '-p', pattern],
                               cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
        workspace = out.parent / 'native-gist-inputs'
        workspace.mkdir(exist_ok=False)
        source_file = workspace / 'gist-960-euclidean.hdf5'
        with urllib.request.urlopen(gist_matrix.DOWNLOAD_URL, timeout=120) as response, source_file.open('xb') as target:
            shutil.copyfileobj(response, target, length=1 << 20)
        matrix = workspace / 'matrices'
        manifest = gist_matrix.export(source_file, matrix)
        write(out / 'matrix-manifest.json', manifest)
        # This exact file was downloaded into this run's fresh workspace; no operator cache is touched.
        source_file.unlink()
        host['matrixManifestSha256'] = gist_matrix.digest(out / 'matrix-manifest.json')
        retained_size = sum(p.stat().st_size for p in matrix.iterdir() if p.is_file())
        java = Path(env['JAVA_HOME']) / 'bin/java'
        for number, arm in enumerate(['brute', 'hnsw', 'hnsw', 'brute'], 1):
            prefix = f'fork-{number}-{arm}'
            preflight.idle(out, prefix + '-preflight')
            free = shutil.disk_usage(out).free
            if free < 2 * retained_size: raise ValueError('insufficient free disk for timing')
            write(out / (prefix + '-disk.json'), {'freeBytes': free, 'retainedWorkspaceBytes': retained_size})
            command = [str(java), '--add-modules=jdk.incubator.vector', '--enable-native-access=ALL-UNNAMED',
                       '-Xmx12g', '-cp', cp, 'com.integrallis.memory.bench.PublishedVectorRecall', arm,
                       str(matrix / 'train.bin'), str(matrix / 'queries.bin'), str(out / prefix), source]
            write(out / (prefix + '-command.json'), command)
            remaining = deadline - time.monotonic()
            if remaining <= 0: raise TimeoutError('qualification deadline reached')
            with (out / (prefix + '.log')).open('w') as log:
                subprocess.run(['/usr/bin/time', '-v', '-o', str(out / (prefix + '.time.log')), *command],
                               cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=remaining)
        host['status'] = 'complete'
        host['finishedUtc'] = datetime.now(timezone.utc).isoformat()
        write(out / 'host.json', host)
        write(out / 'summary.json', million_vector_report.report(out))
    except BaseException as failure:
        host['status'] = 'failed'
        host['failure'] = str(failure)
        host['finishedUtc'] = datetime.now(timezone.utc).isoformat()
        write(out / 'host.json', host)
        raise


if __name__ == '__main__':
    main()
