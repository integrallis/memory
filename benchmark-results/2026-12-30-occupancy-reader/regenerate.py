"""Describe an incomplete attempt; never derive an accuracy verdict from partial arms."""
from collections import Counter
import hashlib
import json
from pathlib import Path

HERE = Path(__file__).resolve().parent
ATTEMPT = HERE / 'failed-qwen17-1'


def summarize():
    status = json.loads((ATTEMPT / 'status.json').read_text())
    if status != {'status': 'failed', 'error': 'reader did not stop cleanly'}:
        raise ValueError('failed attempt status changed')
    manifest = json.loads((ATTEMPT / 'external-manifest.json').read_text())
    for name in ('receipt.json', 'status.json', 'replicate-1/reader.json', 'replicate-1/reader-observed.json'):
        raw = (ATTEMPT / name).read_bytes()
        if manifest[name] != {'bytes': len(raw), 'sha256': hashlib.sha256(raw).hexdigest()}:
            raise ValueError('retained receipt differs: ' + name)
    receipt = json.loads((ATTEMPT / 'receipt.json').read_text())
    if receipt['sourceCommit'] != '2083f9f045b2659b4b405ee99eb54891ebe26a9c':
        raise ValueError('frozen source differs')
    ledger = json.loads((ATTEMPT / 'completion-ledger.json').read_text())
    counts = Counter((r['replica'], r['arm']) for r in ledger)
    if counts != {(1, 'clean'): 100, (1, 'off'): 46}:
        raise ValueError('partial population differs')
    if len({(r['replica'], r['arm'], r['queryId']) for r in ledger}) != len(ledger):
        raise ValueError('duplicate partial case')
    for row in ledger:
        if len(row['rawRowSha256']) != 64 or any(c not in '0123456789abcdef' for c in row['rawRowSha256']):
            raise ValueError('missing raw row digest')
    lines = (ATTEMPT / 'driver.log').read_text().splitlines()
    for arm, count in (('clean',100),('off',46)):
        observed = [line.split(': ',1)[1] for line in lines if line.startswith(f'replicate 1 {arm}: ')]
        expected = [r['queryId'] for r in ledger if r['arm'] == arm]
        if observed != expected or len(observed) != count:
            raise ValueError('driver/ledger disagreement')
    return {'status':'incomplete', 'sourceCommit':receipt['sourceCommit'], 'startedUtc':receipt['startedUtc'],
            'expectedCompletions':1200, 'observedCompletions':len(ledger),
            'completedArms': [{'replica':1, 'arm':'clean', 'count':100}],
            'partialArms': [{'replica':1, 'arm':'off', 'count':46}],
            'unstartedArms':10, 'accuracyQualified':False,
            'failure':'Cleanup masked the triggering exception; no primary-cause claim.',
            'rawAnswers':'Retained externally; ledger hashes permit reconciliation, not public answer rescoring.'}


if __name__ == '__main__':
    (HERE/'incomplete-summary.json').write_text(json.dumps(summarize(),indent=2,sort_keys=True)+'\n')
