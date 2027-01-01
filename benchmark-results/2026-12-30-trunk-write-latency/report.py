"""Regenerate the published result from raw HTTP intervals and the pinned native dataset."""
import argparse
import hashlib
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / 'memory-bench/harness'))
import trunk_latency as driver
import trunk_workload
import trunk_capacity
from trunk_latency_report import summarize, material_signal, require


def load(path):
    return json.loads(path.read_text())


def sha(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def report(out, dataset):
    require(sha(dataset) == trunk_workload.SOURCE_SHA256, 'native dataset hash differs')
    manifest = load(out / 'manifest.json')
    actual = {str(p.relative_to(out)): sha(p) for p in out.rglob('*')
              if p.is_file() and p != out / 'manifest.json'}
    require(actual == manifest, 'raw artifact manifest differs')
    receipt = load(out / 'receipt.json')
    require(receipt['status'] == 'pass' and len(receipt['sourceCommit']) == 40 and
            len(receipt['bootJarSha256']) == 64, 'incomplete source/runtime receipt')
    require(receipt['protocolSha256'] == sha(HERE / 'PROTOCOL.md') and
            receipt['amendmentSha256'] == sha(HERE / 'AMENDMENT-put-contract.md'), 'protocol differs')
    require(receipt['capacityAmendmentSha256'] == sha(HERE / 'AMENDMENT-vps-capacity.md'), 'capacity amendment differs')
    plan_name = receipt.get('plan', 'original')
    chosen = trunk_capacity.plan(plan_name)
    if plan_name == 'short':
        require(receipt['shortProtocolSha256'] == sha(HERE / 'PROTOCOL-short.md'), 'short protocol differs')
        require(receipt.get('pagedInventoryAmendmentSha256') == sha(HERE / 'AMENDMENT-paged-inventory.md'),
                'paged-inventory amendment differs or is absent (attempt 4 onward)')
    if receipt['capacity'] == 'vps-qualify':
        trunk_capacity.require_capacity(load(out / 'capacity-pilot.json'), source=receipt['sourceCommit'],
                                        hardware=receipt['hostIdentity'], budget_seconds=receipt['budgetSeconds'],
                                        plan=plan_name)
    else:
        require(receipt['capacity'] == 'github', 'pilot is not qualification')
    require(receipt['runtime']['modelSha256'] ==
            '2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6', 'model differs')
    for name in ['vectors-core-0.1.52.jar', 'backend-java-0.5.28.jar', 'modeljars-0.1.86.jar']:
        require(len(receipt['runtime']['librariesSha256'].get(name, '')) == 64, 'runtime hash absent')
    for name, value in receipt['instrumentSha256'].items():
        path = (ROOT / name).resolve()
        require(path.is_relative_to(ROOT) and sha(path) == value, 'instrument differs')
    require(load(out / 'control/control.json')['status'] == 'pass', 'functional control absent')
    claims = trunk_workload.derive(load(dataset))
    commands = trunk_workload.trace(claims, warmup=chosen['warmup'], measured=chosen['measured'])
    require(len(claims) == 2764 and len(commands) == chosen['warmup'] + chosen['measured'],
            'native population differs')
    require(load(out / 'workload.json') == {'sourceSha256': sha(dataset), 'claims': claims, 'trace': commands},
            'native workload differs')
    mapping = load(out / 'seed/mapping.json')
    require(len(mapping) == len(set(mapping.values())) == 2764, 'seed aliases or missing inputs')
    seed_config = load(out / 'seed/config.json')
    results = {'baseline': [], 'contended': []}
    arms = ['baseline', 'contended', 'contended', 'baseline', 'baseline', 'contended']
    require({p.name for p in out.glob('fork-*')} == {f'fork-{i + 1}-{a}' for i, a in enumerate(arms)},
            'missing/extra forks')
    for ordinal, arm in enumerate(arms):
        fork = out / f'fork-{ordinal + 1}-{arm}'
        preflights = sorted(fork.glob('idle-preflight-sample-*.json'),
                            key=lambda p: int(p.stem.rsplit('-', 1)[1]))
        require(preflights, 'missing idle preflight')
        preflight = load(preflights[-1])
        require(len(preflight['idle_percent']) >= 3 and min(preflight['idle_percent'][-3:]) >= 90
                and not preflight['active_workload_pids'], 'non-idle timing')
        config = load(fork / 'config.json')
        for key in ['embedder', 'facts', 'identity', 'index', 'trunks', 'retrieval']:
            require(config[key] == seed_config[key], 'fork configuration changed')
        writes = [json.loads(line) for line in (fork / 'writes.jsonl').read_text().splitlines()]
        rebuilds = [json.loads(line) for line in (fork / 'rebuilds.jsonl').read_text().splitlines()]
        for command, write in zip(commands, writes):
            require(write['storedId'] == mapping[command['id']], 'trace mapped to wrong stored claim')
        summary = summarize(commands, writes, rebuilds, contended=arm == 'contended',
                            minimum_overlap=chosen['minimumOverlap'])
        records = load(fork / 'records.json')
        state = driver.verify_state(claims, mapping, writes, records)
        driver.verify_content(claims, mapping, writes, records)
        expected = {'arm': arm, 'state': state, 'latency': summary}
        require((fork / 'summary.json').read_bytes() == driver.canonical(expected) + b'\n',
                'per-fork summary does not regenerate byte-for-byte')
        results[arm].append(summary)
    result = {'replicates': results, 'signal': material_signal(results['baseline'], results['contended'])}
    require((out / 'result.json').read_bytes() == driver.canonical(result) + b'\n',
            'result does not regenerate byte-for-byte')
    return result


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('output', type=Path)
    parser.add_argument('dataset', type=Path)
    args = parser.parse_args()
    print(json.dumps(report(args.output, args.dataset), indent=2, sort_keys=True))
