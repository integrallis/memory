"""Independent full-population reconciliation of the million-vector experiment."""
import argparse
import hashlib
import json
import math
import re
from pathlib import Path


def require(condition, message):
    if not condition: raise ValueError(message)


def read(path):
    return json.loads(path.read_text())


def digest(path):
    with path.open('rb') as source:
        return hashlib.file_digest(source, 'sha256').hexdigest()


def load_queries(path, queries, rows):
    observed = [json.loads(line) for line in path.read_text().splitlines() if line.strip()]
    require(len(observed) == queries * 2, 'incomplete query/cutoff population')
    result = {}
    for i, row in enumerate(observed):
        q, k = i // 2, (10 if i % 2 == 0 else 40)
        require(row['query'] == q and row['k'] == k, 'query order or cutoff differs')
        require(isinstance(row['searchNanos'], int) and row['searchNanos'] > 0, 'invalid search time')
        hits = row['hits']
        require(len(hits) == k and len({h['id'] for h in hits}) == k, 'missing or repeated hits')
        for hit in hits:
            require(re.fullmatch(r'gist-[0-9]{7}', hit['id']) is not None
                    and int(hit['id'][5:]) < rows, 'unknown result id')
            require(math.isfinite(hit['score']) and -1.00001 <= hit['score'] <= 1.00001, 'invalid cosine score')
        require(hits == sorted(hits, key=lambda h: (-h['score'], h['id'])), 'rank or tie order differs')
        result[q, k] = row
    return result


def percentile(values, p):
    return sorted(values)[math.ceil(len(values) * p) - 1]


def compare(exact, approximate, k):
    require(set(exact) == set(approximate), 'oracle/query population mismatch')
    values, times = [], []
    for key, oracle in exact.items():
        if key[1] != k: continue
        actual = approximate[key]
        values.append(len({h['id'] for h in oracle['hits']} & {h['id'] for h in actual['hits']}) / k)
        times.append(actual['searchNanos'] / 1e6)
    require(bool(values), 'empty cutoff population')
    mean = sum(values) / len(values)
    return {'queries': len(values), 'meanRecall': mean, 'worstRecall': min(values),
            'perfectQueries': sum(v == 1 for v in values),
            'perfectQueryRate': sum(v == 1 for v in values) / len(values),
            'atLeast0_99': mean >= 0.99, 'atLeast0_995': mean >= 0.995,
            'searchMsP50': percentile(times, .50), 'searchMsP95': percentile(times, .95),
            'percentileDefinition': 'nearest rank'}


def verify_zero_rows(result, manifest):
    require(result['zeroTrainRows'] == manifest['files']['train.bin']['zeroRows']
            == [7030, 113718, 141476, 184972, 192125, 224797, 244963, 244966, 618475, 620273]
            and result['zeroQueryRows'] == manifest['files']['queries.bin']['zeroRows'] == [],
            'native zero rows changed')


def verify_vectors_runtime(runtime):
    names = [name for name in runtime if name.startswith('vectors-') and name.endswith('.jar')]
    require(all(name in names for name in ['vectors-core-0.1.52.jar', 'vectors-db-0.1.52.jar'])
            and all(name.endswith('-0.1.52.jar') for name in names), 'wrong or mixed Vectors runtime')


def report(root):
    host = read(root / 'host.json')
    require(host['status'] == 'complete', 'incomplete run')
    require(re.fullmatch('[a-f0-9]{40}', host['source']) is not None, 'missing source commit')
    protocol = Path(__file__).resolve().parents[2] / 'benchmark-results/2026-12-30-million-vector-recall/PROTOCOL.md'
    require(host['protocolSha256'] == digest(protocol), 'protocol differs')
    require(host['sourceAmendmentSha256'] == digest(protocol.with_name('AMENDMENT-source-mirror.md')), 'source amendment differs')
    require(host['zeroAmendmentSha256'] == digest(protocol.with_name('AMENDMENT-native-zero-rows.md')), 'zero-row amendment differs')
    require(host['dependencyAmendmentSha256'] == digest(protocol.with_name('AMENDMENT-vectors-0.1.52.md')), 'dependency amendment differs')
    require(host['runtimeSha256'] == digest(root / 'runtime.json'), 'runtime evidence changed')
    runtime = read(root / 'runtime.json')
    verify_vectors_runtime(runtime)
    require(host['matrixManifestSha256'] == digest(root / 'matrix-manifest.json'), 'matrix manifest changed')
    manifest = read(root / 'matrix-manifest.json')
    require(manifest['sourceSha256'] == '8e95831936bfdbfa0a56086942e2cf98cd703517c67f985914183eb4cdbf026a'
            and manifest['sourceBytes'] == 3844648288, 'published source differs')
    require(manifest['sourceMetric'] == 'euclidean' and manifest['measuredMetric'] == 'cosine', 'wrong geometry')
    for name, rows in [('train.bin', 1_000_000), ('queries.bin', 1_000)]:
        entry = manifest['files'][name]
        require(entry['rows'] == rows and entry['dimensions'] == 960
                and entry['bytes'] == 16 + rows * 960 * 4, 'native population changed')
    data, summaries = [], []
    for number, arm in enumerate(['brute', 'hnsw', 'hnsw', 'brute'], 1):
        prefix = f'fork-{number}-{arm}'
        samples = list(root.glob(prefix + '-preflight-sample-*.json'))
        require(bool(samples), 'missing idle preflight')
        latest = max(samples, key=lambda p: int(p.stem.rsplit('-', 1)[1]))
        idle = read(latest)
        require(len(idle['idle_percent']) >= 4 and min(idle['idle_percent'][-3:]) >= 90
                and idle['active_workload_pids'] == [], 'timing ran without an idle host')
        disk = read(root / (prefix + '-disk.json'))
        require(disk['retainedWorkspaceBytes'] >= 16 + 1_000_000 * 960 * 4
                and disk['freeBytes'] >= 2 * disk['retainedWorkspaceBytes'], 'disk preflight failed')
        path = root / prefix
        result = read(path / 'result.json')
        require(result['status'] == 'complete' and result['kind'] == 'published-million-vector', 'incomplete or synthetic fork')
        require(result['sourceCommit'] == host['source'] and result['arm'] == arm, 'source/arm differs')
        require(result['indexed'] == result['rows'] == 1_000_000 and result['queries'] == 1_000
                and result['dimension'] == 960 and result['metric'] == 'COSINE'
                and result['warmupQueries'] == 20, 'population or configuration differs')
        require('-Xmx12g' in result['jvmArgs'], 'heap differs')
        require(result['trainSha256'] == manifest['files']['train.bin']['sha256']
                and result['queriesSha256'] == manifest['files']['queries.bin']['sha256'], 'export changed between forks')
        require(result['observationsSha256'] == digest(path / 'queries.jsonl')
                and result['configurationSha256'] == digest(path / 'configuration.txt'), 'observation/configuration hash mismatch')
        config = (path / 'configuration.txt').read_text()
        if arm == 'brute': require('BruteForceVectorIndex' in config and 'exact full scan' in config, 'wrong oracle')
        else:
            for expected in ['indexType=HNSW', 'metric=COSINE', 'quantizerKind=NONE',
                             'HnswParams[m=16, efConstruction=200, threads=1]', 'adapter-managed defaults']:
                require(expected in config, 'wrong HNSW configuration: ' + expected)
        observed = load_queries(path / 'queries.jsonl', 1_000, 1_000_000)
        data.append(observed)
        verify_zero_rows(result, manifest)
        samples = result['heapSamples']
        require(samples and all(s['usedBytes'] > 0 for s in samples), 'missing heap observations')
        timing = (root / f'fork-{number}-{arm}.time.log').read_text()
        rss = re.search(r'Maximum resident set size \(kbytes\):\s*(\d+)', timing)
        require(rss is not None and int(rss.group(1)) > 0, 'missing process RSS')
        summaries.append({'fork': number, 'arm': arm, 'ingestionMs': result['ingestionNanos'] / 1e6,
                          'commitMs': result['commitNanos'] / 1e6,
                          'peakSampledHeapBytes': max(s['usedBytes'] for s in samples),
                          'peakProcessRssBytes': int(rss.group(1)) * 1024})
    for key in data[0]:
        require(data[0][key]['hits'] == data[3][key]['hits'], 'brute forks disagree')
        if key[1] == 10:
            require(data[0][key]['hits'] == data[0][key[0], 40]['hits'][:10], 'oracle cutoffs disagree')
    for summary, observations in zip(summaries, data):
        summary['cutoffs'] = {str(k): compare(data[0], observations, k) for k in [10, 40]}
    return {'status': 'complete', 'metric': 'COSINE on native GIST vectors', 'forks': summaries,
            'hnswRepeatIdDifferences': sum(data[1][key]['hits'] != data[2][key]['hits'] for key in data[1])}


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('record', type=Path)
    args = parser.parse_args()
    print(json.dumps(report(args.record), indent=2, sort_keys=True))
