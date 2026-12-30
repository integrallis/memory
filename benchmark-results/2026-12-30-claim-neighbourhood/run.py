"""Frozen same-runtime full-scan/indexed JMH comparison; refuses reuse of output."""
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import time

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
from home_paths import display


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def idle_sample(out, name):
    sample = subprocess.check_output(['top', '-l', '4', '-s', '2', '-n', '0'], text=True)
    inventory = subprocess.check_output(['ps', '-eo', 'pid=,ppid=,pcpu=,comm='], text=True)
    (out / (name + '.log')).write_text(sample + '\n' + inventory)
    values = [float(value) for value in re.findall(r'([0-9.]+)% idle', sample)]
    # Record executable names only: unrelated process arguments may contain private data.
    active = []
    for line in inventory.splitlines():
        parts = line.split(None, 3)
        if len(parts) != 4 or float(parts[2]) < 1:
            continue
        command = parts[3]
        if int(parts[0]) != os.getpid() and Path(command).name.lower() in {
            'java', 'python', 'python3', 'jbang', 'llama-server', 'llama-cli'}:
            active.append(int(parts[0]))
    report = {'idle_percent': values, 'active_workload_pids': active,
              'free_bytes': shutil.disk_usage(out).free}
    (out / (name + '.json')).write_text(json.dumps(report, indent=2) + '\n')
    if len(values) < 4 or min(values[-3:]) < 90 or active or report['free_bytes'] < 2 * 1024**3:
        return False
    return True


def idle(out, name):
    for attempt in range(1, 19):
        if idle_sample(out, name + '-sample-' + str(attempt)):
            return
        print(name + ': waiting for an idle host; retained sample ' + str(attempt), flush=True)
        if attempt < 18:
            time.sleep(10)
    raise SystemExit('host preflight failed; retained samples, no timing permitted')


def main():
    if len(sys.argv) != 2:
        raise SystemExit('usage: run.py NEW_EXTERNAL_OUTPUT_DIRECTORY')
    out = Path(sys.argv[1]).resolve()
    out.mkdir(parents=True, exist_ok=False)
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT).strip():
        raise SystemExit('measured source must be clean')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    idle(out, 'preflight-initial')
    jdk = Path(os.environ['JAVA_HOME'])
    libs, classes = out / 'libs', out / 'classes'
    classes.mkdir()
    meta = {'source': source, 'protocol_sha256': digest(HERE / 'PROTOCOL.md'),
            'started_utc': datetime.now(timezone.utc).isoformat(), 'platform': platform.platform(),
            'amendment_sha256': digest(HERE / 'AMENDMENT-idle-preflight.md'),
            'ci_host_amendment_sha256': digest(HERE / 'AMENDMENT-ci-host.md'),
            'host_state': 'idle-host preflight required; component comparison only',
            'hardware': {k: subprocess.check_output(['sysctl', '-n', k], text=True).strip()
                         for k in ['machdep.cpu.brand_string', 'hw.memsize', 'hw.logicalcpu', 'hw.physicalcpu']},
            'java': subprocess.run([str(jdk / 'bin/java'), '-version'], capture_output=True, text=True).stderr}
    (out / 'host.json').write_text(json.dumps(meta, indent=2, sort_keys=True) + '\n')

    def run(name, args, cwd=ROOT):
        with (out / name).open('w') as log:
            subprocess.run(args, cwd=cwd, stdout=log, stderr=subprocess.STDOUT, check=True)

    run('build.log', ['./gradlew', '-I', str(HERE / 'benchlibs.init.gradle'), 'claimBenchLibs',
                      '-PclaimBench.out=' + str(libs), '-PreleasedArtifactsOnly=true', '--max-workers=2', '--no-daemon'])
    jars = sorted(libs.glob('*.jar'))
    cp = os.pathsep.join(map(str, jars))
    sources = sorted((HERE / 'harness').rglob('*.java'))
    run('javac.log', [str(jdk / 'bin/javac'), '--add-modules=jdk.incubator.vector',
                      '-cp', cp, '-processorpath', cp, '-d', str(classes), *map(str, sources)])
    run('jar.log', [str(jdk / 'bin/jar'), '--create', '--file', str(out / 'harness.jar'), '-C', str(classes), '.'])
    cp = str(out / 'harness.jar') + os.pathsep + cp
    artifacts = {p.name: digest(p) for p in jars + [out / 'harness.jar']}
    (out / 'artifacts.json').write_text(json.dumps(artifacts, indent=2, sort_keys=True) + '\n')
    java = [str(jdk / 'bin/java'), '--add-modules=jdk.incubator.vector', '--enable-native-access=ALL-UNNAMED', '-Xmx1g', '-cp', cp]
    run('oracle.log', java + ['com.integrallis.memory.bench.ClaimLookupBench'])
    idle(out, 'preflight-before-timing')
    for number, arm in enumerate(['full', 'indexed', 'indexed', 'full'], 1):
        name = str(number) + '-' + arm
        print('Starting ' + name, flush=True)
        run(name + '.log', java + ['org.openjdk.jmh.Main', 'ClaimLookupBench.prepareAndWalk',
            '-p', 'route=' + arm, '-p', 'count=100,1000,10000', '-f', '3', '-wi', '3', '-i', '5',
            '-w', '1s', '-r', '1s', '-t', '1', '-prof', 'gc', '-rf', 'json', '-rff', str(out / (name + '.json'))])
    manifest = {}
    for file in sorted(out.iterdir()):
        if file.suffix in {'.json', '.log'}:
            original = file.read_bytes()
            published = display(original.decode()).encode()
            manifest[file.name] = {'original_sha256': hashlib.sha256(original).hexdigest(),
                                   'published_sha256': hashlib.sha256(published).hexdigest()}
            (out / ('published-' + file.name)).write_bytes(published)
    (out / 'publication.json').write_text(json.dumps(manifest, indent=2, sort_keys=True) + '\n')
    print('Complete; originals and redacted publication copies retained at ' + display(str(out)), flush=True)


if __name__ == '__main__':
    main()
