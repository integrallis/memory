"""Bounded local qualification from clean committed source; retain failed attempts."""
import argparse
import hashlib
import json
import os
import platform
import subprocess
from datetime import datetime, timezone
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent


def digest(path):
    if path.is_file():
        with path.open('rb') as f:
            return hashlib.file_digest(f, 'sha256').hexdigest()
    h = hashlib.sha256()
    for file in sorted(p for p in path.rglob('*') if p.is_file()):
        h.update((file.relative_to(path).as_posix() + '\0' + digest(file) + '\n').encode())
    return h.hexdigest()


def main():
    p = argparse.ArgumentParser()
    p.add_argument('output', type=Path)
    p.add_argument('dataset', type=Path)
    p.add_argument('cache', type=Path)
    args = p.parse_args()
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT).strip():
        raise RuntimeError('source must be clean and committed')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    java = str(Path(os.environ['JAVA_HOME']) / 'bin/java')
    receipt = {'source': source, 'startedAt': datetime.now(timezone.utc).isoformat(),
               'platform': platform.platform(), 'cpuCount': os.cpu_count(),
               'java': subprocess.run([java, '-version'], text=True, capture_output=True, check=True).stderr,
               'instruments': {path.name: digest(path) for path in HERE.iterdir() if path.is_file()},
               'attempts': []}
    receipt_path = out / 'receipt.json'
    def save(): receipt_path.write_text(json.dumps(receipt, indent=2, sort_keys=True) + '\n')
    save()
    import report
    population = report.native_queries(args.dataset.resolve())
    receipt['nativePopulation'] = {'questions': len(population), 'turnOccurrences': sum(len(q['docs']) for q in population.values()), 'goldOccurrences': sum(len(q['gold']) for q in population.values())}
    save()
    cp = out / 'classpath.txt'
    build = ['./gradlew', '-PreleasedArtifactsOnly=true', '-I', str(HERE / 'runtime.gradle'),
             '-PparityRuntime=' + str(cp), ':memory-bench:writeIndexParityRuntime']
    with (out / 'build.log').open('w') as log:
        subprocess.run(build, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, check=True, timeout=900)
    classpath = cp.read_text()
    receipt['runtime'] = [{'path': str(path), 'sha256': digest(path)} for path in map(Path, classpath.split(os.pathsep)) if path.exists()]
    save()
    for n in (1, 2, 3):
        command = [java, '-Xms512m', '-Xmx4g', '--add-modules=jdk.incubator.vector', '--enable-native-access=ALL-UNNAMED',
                   '-cp', classpath, 'com.integrallis.memory.bench.CappedIndexParity', str(out / f'replicate-{n}'),
                   str(args.dataset.resolve()), str(args.cache.resolve())]
        attempt = {'replicate': n, 'startedAt': datetime.now(timezone.utc).isoformat()}
        receipt['attempts'].append(attempt)
        save()
        try:
            with (out / f'replicate-{n}.log').open('w') as log:
                result = subprocess.run(command, cwd=ROOT, stdout=log, stderr=subprocess.STDOUT, timeout=2700)
            attempt['exitCode'] = result.returncode
        except subprocess.TimeoutExpired:
            attempt['timeoutSeconds'] = 2700
            raise
        finally:
            attempt['finishedAt'] = datetime.now(timezone.utc).isoformat()
            save()
        if result.returncode:
            raise RuntimeError(f'replicate {n} failed; preserved, no retry')
    receipt['finishedAt'] = datetime.now(timezone.utc).isoformat()
    save()


if __name__ == '__main__':
    main()
