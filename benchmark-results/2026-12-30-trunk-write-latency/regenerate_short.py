"""Re-derive attempt 3 (short plan, ccx33): pilot admission and the qualification's failure.

Checks every archived file of attempt-3-ccx33-short against publication.json (compressed and
original bytes) and both runs' own manifests, then re-derives what the frozen runner decided:
the pilot projection and its admission, the one verified baseline fork, and the contended fork
whose record inventory failed with the server out of heap. The output is a failure record. No
latency figure is printed: one of six forks verified, so the decision rule cannot be evaluated.
"""
import gzip
import hashlib
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
ARCHIVE = HERE / 'attempt-3-ccx33-short'
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import trunk_capacity
import trunk_workload
from trunk_latency_report import require, summarize

SOURCE = '8c9d5ecb314155d9e8ec50366dc0eef1e14e3cb7'
DELETE_BY = '2026-12-31T23:12:00Z'
FROZEN = [('protocolSha256', 'PROTOCOL.md'), ('amendmentSha256', 'AMENDMENT-put-contract.md'),
          ('capacityAmendmentSha256', 'AMENDMENT-vps-capacity.md'),
          ('hostAmendmentSha256', 'AMENDMENT-ccx33-host.md'), ('shortProtocolSha256', 'PROTOCOL-short.md')]


def sha(data):
    return hashlib.sha256(data).hexdigest()


def unpack():
    publication = json.loads((ARCHIVE / 'publication.json').read_text())
    require(publication['source'] == SOURCE and publication['plan'] == 'short' and
            publication['result'] == 'qualification-failed-record-inventory' and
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


def run(raw, prefix):
    files = {name[len(prefix):]: data for name, data in raw.items() if name.startswith(prefix)}
    manifest = json.loads(files['manifest.json'])
    require(manifest == {name: sha(data) for name, data in files.items() if name != 'manifest.json'},
            'run manifest differs from archived files: ' + prefix)
    receipt = json.loads(files['receipt.json'])
    require(receipt['sourceCommit'] == SOURCE and receipt['plan'] == 'short' and
            receipt['deleteBy'] == DELETE_BY, 'receipt identity differs: ' + prefix)
    for key, name in FROZEN:
        require(receipt[key] == sha((HERE / name).read_bytes()), 'frozen document differs: ' + name)
    return files, receipt


def jsonl(data):
    return [json.loads(line) for line in data.splitlines()]


def main():
    publication, raw = unpack()
    spec = raw['host/spec.txt'].decode()
    require('AMD EPYC-Milan Processor' in spec and 'openjdk version "25.' in spec, 'host spec differs')

    pilot, pilot_receipt = run(raw, 'pilot/')
    require(pilot_receipt['status'] == 'pilot-complete' and pilot_receipt['capacity'] == 'vps-pilot',
            'pilot receipt differs')
    capacity = json.loads(pilot['capacity.json'])
    projected = trunk_capacity.project(capacity)
    require(projected == capacity['projectedQualificationSeconds'], 'projection does not re-derive')

    qualify, receipt = run(raw, 'qualify/')
    require(receipt['capacity'] == 'vps-qualify' and receipt['status'] == 'failed' and
            receipt['failureType'] == 'ValueError', 'qualification receipt differs')
    require(json.loads(qualify['capacity-pilot.json']) == capacity, 'qualification used a different pilot')
    budget = receipt['budgetSeconds']
    trunk_capacity.require_capacity(capacity, source=SOURCE, hardware=receipt['hostIdentity'],
                                    budget_seconds=budget, plan='short')
    require(receipt['runtime']['jvmArguments'][-1] == '-Xmx8g', 'heap limit differs from the protocol')

    chosen = trunk_capacity.plan('short')
    workload = json.loads(qualify['workload.json'])
    trace = workload['trace']
    require(workload['sourceSha256'] == trunk_workload.SOURCE_SHA256 and len(workload['claims']) == 2764 and
            trace == trunk_workload.trace(workload['claims'], warmup=chosen['warmup'],
                                          measured=chosen['measured']), 'native workload differs')
    require(len(json.loads(qualify['seed/mapping.json'])) == 2764, 'seed did not admit every native claim')

    forks = sorted({name.split('/')[0] for name in qualify if name.startswith('fork-')})
    require(forks == ['fork-1-baseline', 'fork-2-contended'], 'fork set differs')
    observed = {}
    for fork, contended in [('fork-1-baseline', False), ('fork-2-contended', True)]:
        writes, rebuilds = jsonl(qualify[fork + '/writes.jsonl']), jsonl(qualify[fork + '/rebuilds.jsonl'])
        require([w['id'] for w in writes] == [c['id'] for c in trace] and
                all(w['status'] == 200 for w in writes), 'write trace incomplete: ' + fork)
        require(all(r['status'] == 200 for r in rebuilds) and bool(rebuilds) == contended,
                'rebuild observations differ from the arm: ' + fork)
        # Interval and receipt integrity only; the summary of an unverified fork is not published.
        latency = summarize(trace, writes, rebuilds, contended=contended,
                            minimum_overlap=chosen['minimumOverlap'])
        observed[fork] = (writes, rebuilds, latency)
    baseline_summary = json.loads(qualify['fork-1-baseline/summary.json'])
    require(baseline_summary['latency'] == observed['fork-1-baseline'][2] and
            'fork-1-baseline/records.json' in qualify, 'baseline fork summary does not regenerate')
    require(not {'fork-2-contended/records.json', 'fork-2-contended/summary.json'} & set(qualify),
            'contended fork has a state record it should not have')

    console = raw['qualify.console'].decode()
    require('records = running.client.records()' in console and
            'ValueError: record inventory failed' in console and 'exit=1' in console,
            'runner failure not retained')
    log = qualify['fork-2-contended/server.log'].decode()
    require('java.lang.OutOfMemoryError: Java heap space' in log and
            'RecordController.records(RecordController.java:141)' in log, 'server failure not retained')

    writes, rebuilds, _ = observed['fork-2-contended']
    trunk_ids = {i for r in rebuilds for i in r['ids']}
    pilot_records = json.loads(pilot['fork-2-contended/records.json'])
    pilot_trunks = [r for r in pilot_records if r['memoryType'] == 'trunk']
    pilot_current = [r for r in pilot_trunks if r.get('validTo') is None and r.get('expiredAt') is None]
    pilot_rebuilds = jsonl(pilot['fork-2-contended/rebuilds.jsonl'])

    host = publication['host']
    print(f"host: {host['type']} {host['location']}, {capacity['hardware']['cpuCount']} CPUs, "
          f"source {SOURCE[:12]}, plan short")
    print(f"pilot projected qualification seconds: {projected}; budget {budget:.0f}, "
          f"admissible <= {budget - 3600:.0f}: admitted")
    print(f"fork-1-baseline: {len(observed['fork-1-baseline'][0])}/{len(trace)} writes HTTP 200; "
          "runner's state check passed, latency summary regenerates")
    print(f"fork-2-contended: {len(writes)}/{len(trace)} writes HTTP 200, {len(rebuilds)} rebuilds HTTP 200, "
          f"{len(trunk_ids)} distinct trunk ids returned")
    print(f"fork-2-contended wall seconds, first write start to last write end: "
          f"{(writes[-1]['endNs'] - writes[0]['startNs']) / 1e9:.0f}")
    print("fork-2-contended record inventory: GET /api/v1/records failed; server log: "
          "OutOfMemoryError: Java heap space at RecordController.records (-Xmx8g)")
    print(f"pilot contended fork, for scale: {len(pilot_rebuilds)} rebuilds left {len(pilot_trunks)} trunk "
          f"versions in the inventory, {len(pilot_current)} current")
    print("forks 3-6: not run; runner exited 1 at " + console.strip().splitlines()[-1])
    print("decision rule: not evaluated (1 of 6 forks verified); no material-signal or null verdict exists")


if __name__ == '__main__':
    main()
