"""Frozen, bounded HTTP contention experiment. Preserve every failed attempt."""
import argparse
from datetime import datetime, timezone
import hashlib
import importlib.util
import io
import json
import os
from pathlib import Path
import platform
import shutil
import subprocess
import sys
import time
import urllib.request
import zipfile

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import trunk_latency as driver
import trunk_workload
import trunk_capacity
from trunk_latency_report import summarize, material_signal, require

spec = importlib.util.spec_from_file_location('idle_control', HERE.parent / '2026-12-30-recipe-rebuild/run.py')
idle_control = importlib.util.module_from_spec(spec)
spec.loader.exec_module(idle_control)


def file_hash(path):
    with Path(path).open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def runtime(jar, source, java):
    with zipfile.ZipFile(jar) as archive:
        require(archive.read('META-INF/memory-server-build.properties').decode().strip() == 'commit=' + source,
                'server source differs from instrument')
        libraries = {Path(n).name: driver.digest(archive.read(n)) for n in archive.namelist()
                     if n.startswith('BOOT-INF/lib/') and n.endswith('.jar')}
        for name in ['vectors-core-0.1.52.jar', 'backend-java-0.5.28.jar', 'modeljars-0.1.86.jar']:
            require(name in libraries, 'released runtime dependency missing: ' + name)
        marker = 'BOOT-INF/lib/second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m-2.0.0-q4_k_m.2.jar'
        with zipfile.ZipFile(io.BytesIO(archive.read(marker))) as model:
            metadata = json.loads(model.read('META-INF/modeljars/model.json'))
    sha = '2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6'
    weights = Path.home() / '.modeljars/cache/sha256' / sha[:2] / sha / 'model.gguf'
    require(metadata['sha256'] == sha and metadata['sizeBytes'] == 20999104 and
            weights.stat().st_size == 20999104 and file_hash(weights) == sha, 'model bytes differ')
    return {'librariesSha256': libraries, 'modelSha256': sha, 'modelSizeBytes': 20999104,
            'javaVersion': subprocess.run([str(java), '-version'], capture_output=True, text=True,
                                           timeout=15, check=True).stderr.strip(),
            'jvmArguments': ['--add-modules=jdk.incubator.vector', '--enable-native-access=ALL-UNNAMED', '-Xmx8g'],
            'embedderWorkers': 2}


def inventory(path):
    return {str(p.relative_to(path)): file_hash(p) for p in sorted(path.rglob('*')) if p.is_file()}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('out', type=Path)
    parser.add_argument('--capacity', choices=['github', 'vps-pilot', 'vps-qualify'], default='github')
    parser.add_argument('--delete-by', help='Approved host deadline, ISO-8601 UTC; required for VPS')
    parser.add_argument('--pilot', type=Path, help='Completed same-source, same-host capacity pilot')
    parser.add_argument('--plan', choices=sorted(trunk_capacity.PLANS), default='original',
                        help='Frozen trace plan: original (PROTOCOL.md) or short (PROTOCOL-short.md)')
    args = parser.parse_args()
    chosen = trunk_capacity.plan(args.plan)
    require(args.plan == 'original' or args.capacity != 'github', 'the short plan runs on a VPS only')
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    require(not subprocess.check_output(['git', 'status', '--porcelain'], cwd=ROOT).strip(),
            'commit instrument before qualification')
    source = subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=ROOT, text=True).strip()
    started = time.monotonic()
    host_identity = {'hostname': platform.node(), 'cpuCount': os.cpu_count(),
                     'machineIdSha256': file_hash(Path('/etc/machine-id')) if Path('/etc/machine-id').exists() else None}
    budget = 3.7 * 3600
    pilot = None
    if args.capacity != 'github':
        require(args.delete_by is not None, 'VPS requires its approved deletion deadline')
        delete_by = datetime.fromisoformat(args.delete_by.replace('Z', '+00:00'))
        require(delete_by.utcoffset() is not None, 'deletion deadline must include timezone')
        remaining = (delete_by - datetime.now(timezone.utc)).total_seconds()
        require(900 < remaining <= 24 * 3600, 'VPS deadline outside the approved 24-hour window')
        budget = min(3600 if args.capacity == 'vps-pilot' else 22 * 3600, remaining - 900)
        if args.capacity == 'vps-qualify':
            require(args.pilot is not None, 'qualification requires the capacity pilot')
            pilot = json.loads(args.pilot.read_text())
            trunk_capacity.require_capacity(pilot, source=source, hardware=host_identity, budget_seconds=budget,
                                            plan=args.plan)
            driver.dump(out / 'capacity-pilot.json', pilot)
    deadline = started + budget
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    work = out.parent / (out.name + '-private')
    work.mkdir(mode=0o700)
    credential_path = work / 'principals.json'
    receipt = {'sourceCommit': source, 'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
               'platform': platform.platform(), 'hardware': idle_control.hardware(), 'budgetSeconds': budget, 'capacity': args.capacity, 'deleteBy': args.delete_by,
               'hostIdentity': host_identity,
               'protocolSha256': file_hash(HERE / 'PROTOCOL.md'),
               'amendmentSha256': file_hash(HERE / 'AMENDMENT-put-contract.md'),
               'capacityAmendmentSha256': file_hash(HERE / 'AMENDMENT-vps-capacity.md'),
               'hostAmendmentSha256': file_hash(HERE / 'AMENDMENT-ccx33-host.md'), 'plan': args.plan,
               'status': 'incomplete'}
    if args.plan == 'short':
        receipt['shortProtocolSha256'] = file_hash(HERE / 'PROTOCOL-short.md')
        receipt['pagedInventoryAmendmentSha256'] = file_hash(HERE / 'AMENDMENT-paged-inventory.md')
    driver.dump(out / 'receipt.json', receipt)
    try:
        dataset = work / 'MQuAKE-CF-3k-v2.json'
        url = ('https://raw.githubusercontent.com/princeton-nlp/MQuAKE/'
               'fb43dadc2d8cd19d08ce81c63d957b59deb3f3cd/datasets/MQuAKE-CF-3k-v2.json')
        with urllib.request.urlopen(url, timeout=60) as response:
            dataset.write_bytes(response.read())
        require(file_hash(dataset) == trunk_workload.SOURCE_SHA256, 'dataset differs')
        claims = trunk_workload.derive(json.loads(dataset.read_text()))
        require(len(claims) == 2764 and len({c['subject'] for c in claims}) == 2580, 'native population differs')
        commands = trunk_workload.trace(claims, warmup=chosen['warmup'], measured=chosen['measured'])
        driver.dump(out / 'workload.json', {'sourceSha256': file_hash(dataset), 'claims': claims, 'trace': commands})
        with (out / 'build.log').open('w') as log:
            subprocess.run(['./gradlew', ':memory-server:bootJar', '-PreleasedArtifactsOnly=true',
                            '--max-workers=2', '--no-daemon'], cwd=ROOT, check=True, stdout=log,
                           stderr=subprocess.STDOUT, timeout=max(1, deadline - time.monotonic()))
        jar = ROOT / 'memory-server/build/libs/memory-server-0.0.1-SNAPSHOT.jar'
        control_args = argparse.Namespace(java=java, boot_jar=jar, out=out / 'control', work=work / 'control')
        driver.control(control_args)
        receipt['bootJarSha256'] = file_hash(jar)
        receipt['runtime'] = runtime(jar, source, java)
        receipt['instrumentSha256'] = {str(p.relative_to(ROOT)): file_hash(p) for p in
                                       [Path(__file__), ROOT / 'memory-bench/harness/trunk_latency.py',
                                        ROOT / 'memory-bench/harness/trunk_latency_report.py',
                                        ROOT / 'memory-bench/harness/trunk_workload.py',
                                        ROOT / 'memory-bench/harness/trunk_capacity.py',
                                        ROOT / 'memory-bench/harness/server_auth.py', HERE / 'report.py',
                                        HERE.parent / '2026-12-30-recipe-rebuild/run.py']}
        driver.dump(out / 'receipt.json', receipt)
        token = driver.credentials(credential_path)
        def server(data, log):
            return driver.Server(java, jar, data, log, credential_path, token, deadline)
        seed_out = out / 'seed'; seed_out.mkdir()
        seed_dir = work / 'seed'
        with server(seed_dir, seed_out / 'server.log') as running:
            mapping = driver.seed(running.client, claims, seed_out)
            driver.dump(seed_out / 'config.json', running.config)
        seed_manifest = inventory(seed_dir)
        driver.dump(out / 'seed-manifest.json', seed_manifest)
        results = {'baseline': [], 'contended': []}
        is_pilot = args.capacity == 'vps-pilot'
        arms = ['baseline', 'contended'] if is_pilot else ['baseline', 'contended', 'contended', 'baseline', 'baseline', 'contended']
        selected_commands = commands[:20] if is_pilot else commands
        setup_seconds = time.monotonic() - started
        pilot_seconds = {}
        for ordinal, arm in enumerate(arms):
            require(time.monotonic() < deadline, 'execution budget exhausted')
            fork = out / f'fork-{ordinal + 1}-{arm}'; fork.mkdir()
            data = work / f'fork-{ordinal + 1}'
            shutil.copytree(seed_dir, data)
            require(inventory(data) == seed_manifest, 'restored seed bytes differ')
            retained = sum(p.stat().st_size for root in [out, work] for p in root.rglob('*') if p.is_file())
            require(shutil.disk_usage(out).free >= 2 * retained, 'insufficient retained-workspace headroom')
            idle_control.idle(fork, 'idle-preflight')
            with server(data, fork / 'server.log') as running:
                driver.dump(fork / 'config.json', running.config)
                arm_started = time.monotonic()
                writes, rebuilds = driver.execute(running.client, selected_commands, mapping, fork, arm == 'contended')
                pilot_seconds[arm] = time.monotonic() - arm_started
                records = running.client.records()
                driver.dump(fork / 'records.json', records)
                state = driver.verify_state(claims, mapping, writes, records)
                driver.verify_content(claims, mapping, writes, records)
                if not is_pilot:
                    summary = summarize(commands, writes, rebuilds, contended=arm == 'contended',
                                        minimum_overlap=chosen['minimumOverlap'])
                    driver.dump(fork / 'summary.json', {'arm': arm, 'state': state, 'latency': summary})
                    results[arm].append(summary)
                else:
                    require(len(writes) == 20 and all(w['status'] == 200 for w in writes), 'pilot trace incomplete')
                    require(not arm == 'contended' or rebuilds, 'pilot has no rebuild observations')
                    driver.dump(fork / 'pilot-state.json', state)
            # Only this experiment's completed clone; immutable seed and raw receipts are retained.
            shutil.rmtree(data)
        if is_pilot:
            capacity = {'status': 'pilot-complete', 'sourceCommit': source, 'hardware': host_identity, 'plan': args.plan,
                        'commandsPerArm': 20, 'armSeconds': pilot_seconds, 'setupSeconds': setup_seconds}
            capacity['projectedQualificationSeconds'] = trunk_capacity.project(capacity)
            driver.dump(out / 'capacity.json', capacity)
            receipt['status'] = 'pilot-complete'
        else:
            signal = material_signal(results['baseline'], results['contended'])
            driver.dump(out / 'result.json', {'replicates': results, 'signal': signal})
            receipt['status'] = 'pass'
    except BaseException as error:
        receipt['status'] = 'failed'
        receipt['failureType'] = type(error).__name__
        # Do not serialize provider or credential-bearing exception text into public artifacts.
        raise
    finally:
        credential_path.unlink(missing_ok=True)
        receipt['finishedUtc'] = time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())
        driver.dump(out / 'receipt.json', receipt)
        driver.dump(out / 'manifest.json', inventory(out))


if __name__ == '__main__':
    main()
