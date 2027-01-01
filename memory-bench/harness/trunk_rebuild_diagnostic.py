"""Diagnostic only (#656): where a contended trunk rebuild spends its time. Not a measurement of record.

Seeds the native MQuAKE population through the same driver as the frozen trunk-latency runner,
then runs the first N trace commands with the same closed-loop rebuild client (driver.execute,
contended), and keeps what the server logs once per rebuild: its outcome, attempts, how many
texts it embedded, and each attempt's prepare / lock-wait / lock-hold milliseconds. The
server's /config trunk-embedding counters are read at the end. Nothing here feeds a decision rule.

Usage: trunk_rebuild_diagnostic.py <boot-jar> <dataset> <out-dir> <commands>
"""
import json
import os
from pathlib import Path
import re
import sys
import time

import trunk_latency as driver
import trunk_workload

# The optimistic-retry build's line (13adec599, the 2027-01-01 diagnostic); kept so that run's
# archived log still parses.
LINE = re.compile(
    r'trunk rebuild (?P<segment>.+?): outcome=(?P<outcome>\S+) attempts=(?P<attempts>\d+)'
    r' embedded=(?P<embedded>\d+) phases\(prepare/lockWait/lockHold ms\)=\[(?P<phases>[^\]]*)\]')
PHASE = re.compile(r'(?P<kind>\w+)\((?P<prepare>\d+)/(?P<wait>\d+)/(?P<hold>\d+)/(?P<end>\w+)\)')


# The option-B build's line (#656, owner decision 2027-01-01): one prepare, one lock hold, anchors
# deferred and forced.
DEFERRAL_LINE = re.compile(
    r'trunk rebuild (?P<segment>.+?): outcome=(?P<outcome>\S+) deferred=(?P<deferred>\d+)'
    r' forced=(?P<forced>\d+) embedded=(?P<embedded>\d+) embeddedUnderLock=(?P<under>\d+)'
    r' prepareMs=(?P<prepare>\d+) lockWaitMs=(?P<wait>\d+) lockHoldMs=(?P<hold>\d+)')


def rebuild_lines(log_text):
    """Per rebuild of the option-B build: outcome, anchors deferred and forced, texts embedded
    while preparing and under the lock, and the prepare / lock-wait / lock-hold milliseconds."""
    return [{'outcome': m['outcome'], 'deferred': int(m['deferred']), 'forced': int(m['forced']),
             'embedded': int(m['embedded']), 'embeddedUnderLock': int(m['under']),
             'prepareMs': int(m['prepare']), 'lockWaitMs': int(m['wait']), 'lockHoldMs': int(m['hold'])}
            for m in DEFERRAL_LINE.finditer(log_text)]


def phases(log_text):
    rows = []
    for match in LINE.finditer(log_text):
        rows.append({'outcome': match['outcome'], 'attempts': int(match['attempts']),
                     'embedded': int(match['embedded']),
                     'phases': [{'kind': p['kind'], 'prepareMs': int(p['prepare']), 'lockWaitMs': int(p['wait']),
                                 'lockHoldMs': int(p['hold']), 'end': p['end']}
                                for p in PHASE.finditer(match['phases'])]})
    return rows


def main():
    jar, dataset, out, count = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), int(sys.argv[4])
    out.mkdir(parents=True, exist_ok=False)
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    claims = trunk_workload.derive(json.loads(dataset.read_text()))
    commands = trunk_workload.trace(claims, warmup=10, measured=200)[:count]
    credentials = out / 'principals.json'
    token = driver.credentials(credentials)
    seed, fork = out / 'seed', out / 'fork'
    seed.mkdir()
    fork.mkdir()
    try:
        with driver.Server(java, jar, out / 'data', out / 'server.log', credentials, token,
                           time.monotonic() + 6 * 3600) as running:
            mapping = driver.seed(running.client, claims, seed)
            writes, rebuilds = driver.execute(running.client, commands, mapping, fork, True)
            _, raw = driver.server_auth.principal_request(
                'GET', running.client.port, '/api/v1/config', running.client.token)
            config = json.loads(raw)['data']
    finally:
        credentials.unlink(missing_ok=True)
    report = {'diagnostic': True, 'commands': len(commands),
              'writeMs': [(w['endNs'] - w['startNs']) / 1e6 for w in writes],
              'rebuildMs': [(r['endNs'] - r['startNs']) / 1e6 for r in rebuilds],
              'counters': {k: config.get(k) for k in
                           ['trunkEmbeddingRetries', 'trunkEmbeddingLockFallbacks', 'trunkEmbeddingMaxAttempts',
                            'trunkRebuildDeferrals', 'trunkRebuildForcedAnchors', 'trunkRebuildMaxDeferrals']},
              'rebuildPhases': phases((out / 'server.log').read_text()),
              'rebuilds': rebuild_lines((out / 'server.log').read_text())}
    (out / 'diagnostic.json').write_text(json.dumps(report, indent=1, sort_keys=True) + '\n')
    print(json.dumps({'rebuilds': len(rebuilds), 'counters': report['counters']}, sort_keys=True))


if __name__ == '__main__':
    main()
