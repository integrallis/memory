"""Verify the full rebuild controls and report every qualified replicate separately."""
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
SOURCE = 'dbc4a79473936a09da4556bed7e427d0266a85b4'
DATASET = '3ad9c0bcbf93f41d7004ca6007049c904d2605046b314a2f7ecfb379c64cba6d'
WEIGHTS = ['2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6',
           '374ae99e7e3aeb042d3ed39a0c97ae24ff583eb46bb2b5e21194d2b74b8bbfd8']


def summarize(root=HERE):
    manifest = json.loads((root / 'publication.json').read_text())
    for name, hashes in manifest.items():
        assert hashlib.sha256((root / name).read_bytes()).hexdigest() == hashes['published_sha256'], name
    raw = root / 'raw'
    for phase in ['control', 'measured']:
        host = json.loads((raw / phase / 'host.json').read_text())
        assert host['source'] == SOURCE and host['status'] == 'pass'
        assert host['dataset_sha256'] == DATASET
        assert host['protocol_sha256'] == hashlib.sha256((root / 'PROTOCOL.md').read_bytes()).hexdigest()
        assert host['amendment_sha256'] == hashlib.sha256((root / 'AMENDMENT-ci-host.md').read_bytes()).hexdigest()
    for prefix in ['preflight-initial', 'preflight-1', 'preflight-2', 'preflight-3']:
        samples = sorted((raw / 'measured').glob(prefix + '-sample-*.json'),
                         key=lambda p: int(p.stem.rsplit('-', 1)[1]))
        assert samples
        sample = json.loads(samples[-1].read_text())
        assert len(sample['idle_percent']) == 4 and min(sample['idle_percent'][-3:]) >= 90
        assert not sample['active_workload_pids'] and sample['free_bytes'] >= 2 * 1024**3
    control = json.loads((raw / 'control/replicate-1/result.json').read_text())
    rows = []
    for phase, count in [('control', 1), ('measured', 3)]:
        assert len(list((raw / phase).glob('replicate-*/result.json'))) == count
        for index in range(1, count + 1):
            r = json.loads((raw / phase / f'replicate-{index}/result.json').read_text())
            assert r['sourceCommit'] == SOURCE and r['status'] == 'pass'
            assert r['datasetSha256'] == DATASET
            assert r['documentCount'] == r['initialEmbeddingCalls'] == r['reindexed'] == r['rebuildEmbeddingCalls'] == 10
            assert len(r['documentSha256']) == 10 and r['documentSha256'] == control['documentSha256']
            assert r['queryId'] == control['queryId'] and r['querySha256'] == control['querySha256']
            assert r['refusalPreservedIndex'] and r['freshBParity'] and r['oldRecipeRefusedAfterRebuild']
            assert r['reopenEmbeddingCalls'] == 0 and r['recipeA'] != r['recipeB']
            assert r['servingRecipe']['hash'] == r['recipeB']
            assert r['maxHeapBytes'] == 4 * 1024**3
            assert len(r['returnedIds']) == 5 and r['returnedIds'] == control['returnedIds']
            for model, expected in zip(['modelA', 'modelB'], WEIGHTS):
                assert r[model]['weightsSha256'] == expected and r[model] == control[model]
                assert len(r[model]['tokens']) == 11 and max(r[model]['tokens'].values()) <= 512
            assert r['totalRebuildNanos'] == r['recreatedNanos'] + r['reindexAndOpenNanos']
            if phase == 'measured':
                rows.append({'replicate': index, 'documents': r['reindexed'],
                             **{key.removesuffix("Nanos") + "Ms": r[key] / 1e6 for key in ['modelAReadyNanos', 'modelBReadyNanos',
                                   'recreatedNanos', 'reindexAndOpenNanos', 'totalRebuildNanos']}})
    return {'source': SOURCE, 'status': 'pass', 'unit': 'milliseconds',
            'scope': 'ten native HotpotQA paragraphs; descriptive CI component cost only', 'replicates': rows}


def main():
    result = summarize()
    (HERE / 'summary.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
    lines = ['| replicate | A ready ms | B ready ms | recreate ms | reindex/open ms | total rebuild ms | records |',
             '|---|---:|---:|---:|---:|---:|---:|']
    for r in result['replicates']:
        values = [r[k] for k in ['modelAReadyMs', 'modelBReadyMs', 'recreatedMs', 'reindexAndOpenMs', 'totalRebuildMs']]
        lines.append('| ' + str(r['replicate']) + ' | ' + ' | '.join(f'{v:.3f}' for v in values) + ' | 10 |')
    (HERE / 'table.md').write_text('\n'.join(lines) + '\n')


if __name__ == '__main__':
    main()
