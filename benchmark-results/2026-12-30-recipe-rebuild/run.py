"""Real-model rebuild control, followed separately by idle-host cost replicates."""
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
import urllib.request
from datetime import datetime, timezone

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent


def digest(path):
    sha = hashlib.sha256()
    with path.open('rb') as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b''):
            sha.update(chunk)
    return sha.hexdigest()


def linux_idle_percent(before, after):
    # guest time is already included in user/nice; iowait and steal are not idle.
    delta = [b - a for a, b in zip(before[:8], after[:8])]
    if len(delta) != 8 or min(delta) < 0 or sum(delta) <= 0:
        raise ValueError('invalid CPU accounting interval')
    return 100.0 * delta[3] / sum(delta)


def cpu_sample():
    if platform.system() == 'Darwin':
        sample = subprocess.check_output(['top', '-l', '4', '-s', '2', '-n', '0'], text=True)
        return sample, [float(v) for v in re.findall(r'([0-9.]+)% idle', sample)]
    readings, values = [], []
    for index in range(5):
        if index:
            time.sleep(2)
        readings.append([int(v) for v in Path('/proc/stat').read_text().splitlines()[0].split()[1:]])
        if index:
            values.append(linux_idle_percent(readings[-2], readings[-1]))
    return json.dumps({'cpu_jiffies': readings, 'idle_percent': values}) + '\n', values


def hardware():
    if platform.system() == 'Darwin':
        return {k: subprocess.check_output(['sysctl', '-n', k], text=True).strip()
                for k in ['machdep.cpu.brand_string', 'hw.memsize', 'hw.logicalcpu', 'hw.physicalcpu']}
    return {'cpu': subprocess.check_output(['lscpu'], text=True),
            'memory': Path('/proc/meminfo').read_text()}


def idle_sample(out, name):
    sample, values = cpu_sample()
    inventory = subprocess.check_output(['ps', '-eo', 'pid=,pcpu=,comm='], text=True)
    (out / (name + '.log')).write_text(sample + '\n' + inventory)
    active = []
    for line in inventory.splitlines():
        parts = line.split(None, 2)
        if len(parts) != 3 or int(parts[0]) == os.getpid() or float(parts[1]) < 1:
            continue
        if Path(parts[2]).name.lower() in {'java', 'python', 'python3', 'jbang', 'llama-server', 'llama-cli'}:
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
    raise SystemExit('idle-host preflight failed; no qualified timing permitted')


def main():
    if len(sys.argv) not in (3, 4) or sys.argv[1] not in {'control', 'qualify'}:
        raise SystemExit('run.py control NEW_DIR | qualify NEW_DIR COMPLETED_CONTROL_DIR')
    mode, out = sys.argv[1], Path(sys.argv[2]).resolve()
    out.mkdir(parents=True, exist_ok=False)
    if subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT).strip():
        raise SystemExit('source must be committed and clean')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    if mode == 'qualify':
        if len(sys.argv) != 4:
            raise SystemExit('qualification requires a completed correctness control')
        control = Path(sys.argv[3]).resolve()
        previous = json.loads((control / 'replicate-1/result.json').read_text())
        if previous['status'] != 'pass' or previous['sourceCommit'] != source:
            raise SystemExit('correctness control must pass at the identical source')
        idle(out, 'preflight-initial')
    dataset_url = 'https://raw.githubusercontent.com/OSU-NLP-Group/HippoRAG/d5c8329422e0a0b834a15874545cb6a74b4f9b26/reproduce/dataset/hotpotqa.json'
    dataset_sha = '3ad9c0bcbf93f41d7004ca6007049c904d2605046b314a2f7ecfb379c64cba6d'
    dataset = out.parent.parent / 'qualification-inputs' / 'hotpotqa.json'
    dataset.parent.mkdir(parents=True, exist_ok=True)
    if not dataset.exists():
        with urllib.request.urlopen(dataset_url, timeout=60) as response:
            dataset.write_bytes(response.read())
    if digest(dataset) != dataset_sha:
        raise SystemExit('pinned published input digest mismatch')
    jdk = Path(os.environ['JAVA_HOME'])
    env = dict(os.environ)
    # Record the actual heap from the child; do not inherit arbitrary Java launcher overrides.
    overrides = {k: env.pop(k) for k in ['JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS'] if k in env}
    host = {'source': source, 'mode': mode, 'dataset_url': dataset_url, 'dataset_sha256': dataset_sha, 'protocol_sha256': digest(HERE / 'PROTOCOL.md'),
            'amendment_sha256': digest(HERE / 'AMENDMENT-ci-host.md'),
            'started_utc': datetime.now(timezone.utc).isoformat(), 'platform': platform.platform(),
            'suppressed_launcher_variable_names': sorted(overrides),
            'hardware': hardware()}
    (out / 'host.json').write_text(json.dumps(host, indent=2, sort_keys=True) + '\n')
    with (out / 'build.log').open('w') as log:
        subprocess.run(['./gradlew', '-I', str(HERE / 'runtime.init.gradle'), 'recipeRebuildRuntime',
                        '-PreleasedArtifactsOnly=true', '--max-workers=2', '--no-daemon'], cwd=ROOT,
                       env=env, stdout=log, stderr=subprocess.STDOUT, check=True)
    lines = (out / 'build.log').read_text().splitlines()
    cp = next(line.split('=', 1)[1] for line in lines if line.startswith('RECIPE_CLASSPATH='))
    artifacts = {}
    for name in cp.split(os.pathsep):
        path = Path(name)
        if path.is_file():
            artifacts[str(path)] = digest(path)
        elif path.is_dir():
            for item in sorted(path.rglob('*')):
                if item.is_file():
                    artifacts[str(item)] = digest(item)
    (out / 'runtime.json').write_text(json.dumps(artifacts, indent=2, sort_keys=True) + '\n')
    for replicate in range(1, 2 if mode == 'control' else 4):
        if mode == 'qualify':
            idle(out, 'preflight-' + str(replicate))
        command = [str(jdk / 'bin/java'), '--add-modules=jdk.incubator.vector',
                   '--enable-native-access=ALL-UNNAMED', '-Xmx4g', '-Dvectors.gguf.threads=2',
                   '-Dmemory.bench.dataset.hotpotqa=' + str(dataset),
                   '-cp', cp, 'com.integrallis.memory.bench.RecipeRebuildSweep',
                   str(out / ('replicate-' + str(replicate))), source]
        with (out / ('replicate-' + str(replicate) + '.log')).open('w') as log:
            completed = subprocess.run(command, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT)
        if completed.returncode:
            raise SystemExit('replicate failed; inspect retained replicate-' + str(replicate) + '.log')
    host['finished_utc'] = datetime.now(timezone.utc).isoformat()
    host['status'] = 'pass'
    (out / 'host.json').write_text(json.dumps(host, indent=2, sort_keys=True) + '\n')
    print(mode + ' complete; control timings are not performance evidence', flush=True)


if __name__ == '__main__':
    main()
