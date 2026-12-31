"""Re-derive the ccx33 capacity pilot and the runner's refusal of full qualification.

Checks every archived file of attempt-2-ccx33 against publication.json (compressed and original
bytes), the run's own manifest, the pilot receipt and the native workload. It then recomputes the
frozen projection from the pilot's arm durations and repeats the runner's budget rule. The output
is a capacity record only: pilot commands are warm-ups and never a latency result.
"""
from datetime import datetime
import gzip
import hashlib
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
ARCHIVE = HERE / 'attempt-2-ccx33'
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import trunk_capacity
import trunk_workload
from trunk_latency_report import require

SOURCE = '26f84fb7e0d3e5b713510c0e76a8adf4ad1ca3cf'
DELETE_BY = '2026-12-31T21:45:00Z'


def sha(data):
    return hashlib.sha256(data).hexdigest()


def unpack():
    publication = json.loads((ARCHIVE / 'publication.json').read_text())
    require(publication['source'] == SOURCE and
            publication['result'] == 'pilot-complete-qualification-refused' and
            publication['host']['type'] == 'ccx33', 'attempt identity changed')
    files = publication['files']
    actual = {str(p.relative_to(ARCHIVE)) for p in ARCHIVE.rglob('*') if p.is_file()}
    require(actual == {'publication.json'} | {name + '.gz' for name in files},
            'missing or additional archived files')
    raw = {}
    for name, expected in files.items():
        packed = (ARCHIVE / (name + '.gz')).read_bytes()
        require(sha(packed) == expected['gzipSha256'], 'compressed digest differs: ' + name)
        content = gzip.decompress(packed)
        require(len(content) == expected['bytes'] and sha(content) == expected['sha256'],
                'original bytes differ: ' + name)
        raw[name] = content
    return publication, raw


def main():
    publication, raw = unpack()
    pilot = {name[len('pilot/'):]: data for name, data in raw.items() if name.startswith('pilot/')}
    manifest = json.loads(pilot['manifest.json'])
    require(manifest == {name: sha(data) for name, data in pilot.items() if name != 'manifest.json'},
            'run manifest differs from archived pilot files')
    receipt = json.loads(pilot['receipt.json'])
    require(receipt['status'] == 'pilot-complete' and receipt['capacity'] == 'vps-pilot' and
            receipt['sourceCommit'] == SOURCE and receipt['deleteBy'] == DELETE_BY, 'pilot receipt differs')
    for key, name in [('protocolSha256', 'PROTOCOL.md'), ('amendmentSha256', 'AMENDMENT-put-contract.md'),
                      ('capacityAmendmentSha256', 'AMENDMENT-vps-capacity.md')]:
        require(receipt[key] == sha((HERE / name).read_bytes()), 'frozen document differs: ' + name)
    require(raw['host/source-commit.txt'].decode().strip() == SOURCE and
            raw['host/source-status.txt'] == b'', 'host checkout was not the clean frozen source')
    workload = json.loads(pilot['workload.json'])
    require(workload['sourceSha256'] == trunk_workload.SOURCE_SHA256 and len(workload['claims']) == 2764 and
            len(workload['trace']) == 1020, 'native workload differs')
    require(len(json.loads(pilot['seed/mapping.json'])) == 2764, 'seed did not admit every native claim')
    for fork, contended in [('fork-1-baseline', False), ('fork-2-contended', True)]:
        writes = [json.loads(line) for line in pilot[fork + '/writes.jsonl'].splitlines()]
        rebuilds = [json.loads(line) for line in pilot[fork + '/rebuilds.jsonl'].splitlines()]
        require([w['id'] for w in writes] == [c['id'] for c in workload['trace'][:20]] and
                all(w['status'] == 200 and w['phase'] == 'warmup' for w in writes), 'pilot trace differs')
        require(bool(rebuilds) == contended, 'rebuild observations differ from the arm')
    capacity = json.loads(pilot['capacity.json'])
    projected = trunk_capacity.project(capacity)
    require(projected == capacity['projectedQualificationSeconds'], 'projection does not re-derive')
    console = raw['qualify.console'].decode()
    refused_at = console.strip().splitlines()[-1]
    require('ValueError: pilot projection exceeds capacity including one-hour evidence reserve' in console
            and 'exit=1' in console, 'runner refusal not retained')
    remaining = (datetime.fromisoformat(DELETE_BY.replace('Z', '+00:00')) -
                 datetime.fromisoformat(refused_at.replace('Z', '+00:00'))).total_seconds()
    budget = min(22 * 3600, remaining - 900)
    try:
        trunk_capacity.require_capacity(capacity, source=SOURCE, hardware=capacity['hardware'],
                                        budget_seconds=budget)
        verdict = 'admitted'
    except ValueError:
        verdict = 'refused'
    require(verdict == 'refused', 'the frozen rule would have admitted qualification')
    arms = capacity['armSeconds']
    print(f"host: {publication['host']['type']} {publication['host']['location']}, "
          f"{capacity['hardware']['cpuCount']} CPUs, source {SOURCE[:12]}")
    print(f"pilot setup seconds: {capacity['setupSeconds']:.1f}")
    print(f"pilot baseline arm seconds (20 warm-up writes): {arms['baseline']:.1f}")
    print(f"pilot contended arm seconds (20 warm-up writes): {arms['contended']:.1f}")
    print(f"projected full qualification seconds (fixed 50% contingency): {projected}")
    print(f"qualification budget seconds at refusal: {budget:.0f}; admissible projection: <= {budget - 3600:.0f}")
    print(f"full qualification: {verdict} by the frozen capacity rule; no p99 comparison exists")


if __name__ == '__main__':
    main()
