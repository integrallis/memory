"""Re-derive the rebuild-phase summary of the 2027-01-01 diagnostic (#656). DIAGNOSTIC ONLY.

Parses the archived server log with the harness's own parser (trunk_rebuild_diagnostic.phases) and
prints, per contended rebuild, its outcome, attempts, texts embedded and each attempt's
prepare / lock-wait / lock-hold milliseconds, beside the request intervals the harness kept.
No decision rule reads this.
"""
import gzip
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
RECORD = HERE / 'diagnostic-2027-01-01-rebuild-phases'
sys.path.insert(0, str(HERE.parent.parent / 'memory-bench/harness'))
import trunk_rebuild_diagnostic as diagnostic

log = gzip.decompress((RECORD / 'server.log.gz').read_bytes()).decode()
rows = diagnostic.phases(log)
report = json.loads((RECORD / 'diagnostic.json').read_text())
assert report['diagnostic'] is True and report['commands'] == 60
print('DIAGNOSTIC (ccx33, source 13adec599, first 60 trace commands, contended closed-loop rebuild client)')
print(f"counters at end: {report['counters']}")
print('rebuild request ms: ' + ', '.join(f'{ms:.0f}' for ms in report['rebuildMs']))
writes = sorted(report['writeMs'])
print(f'writes: {len(writes)}, p50 {writes[len(writes) // 2]:.0f} ms, max {writes[-1]:.0f} ms')
for n, row in enumerate(rows, 1):
    phases = '; '.join(f"{p['kind']} prepare {p['prepareMs']} wait {p['lockWaitMs']} hold {p['lockHoldMs']} {p['end']}"
                       for p in row['phases'])
    print(f"rebuild {n}: outcome {row['outcome']}, attempts {row['attempts']}, embedded {row['embedded']}: {phases}")
