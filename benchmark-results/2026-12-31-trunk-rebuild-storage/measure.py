"""#840 functional measurement: seed the native population, then 20 x (one trace write + POST /trunks).

Usage: measure840.py <repo-with-harness> <boot-jar> <dataset> <out-dir> <label>
Reports stored trunk versions, unpaged /records bytes, paged traversal (if supported), data-dir
bytes and heap used after a full GC (jcmd). Functional numbers only; not a latency measurement.
"""
import json, os, subprocess, sys, time
from pathlib import Path
repo, jar, dataset, out, label = Path(sys.argv[1]), Path(sys.argv[2]), Path(sys.argv[3]), Path(sys.argv[4]), sys.argv[5]
sys.path.insert(0, str(repo / 'memory-bench/harness'))
import trunk_latency as driver, trunk_workload, server_auth
from urllib.parse import urlencode
out.mkdir(parents=True, exist_ok=False)
java = Path(os.environ['JAVA_HOME']) / 'bin/java'
claims = trunk_workload.derive(json.loads(dataset.read_text()))
commands = trunk_workload.trace(claims, warmup=10, measured=200)[:20]
cred = out / 'principals.json'
token = driver.credentials(cred)
data = out / 'data'
seed_out = out / 'seed'; seed_out.mkdir()
result = {'label': label}
with driver.Server(java, jar, data, out / 'server.log', cred, token, time.monotonic() + 7200) as running:
    c = running.client
    mapping = driver.seed(c, claims, seed_out)
    for cmd in commands:
        row = c.write(cmd, mapping[cmd['id']]); assert row['status'] == 200, row
        rb = c.rebuild(); assert rb['status'] == 200
    rows = c.records()
    raw_status, raw = server_auth.principal_request('GET', c.port, '/api/v1/records?' + urlencode(driver.SCOPE), c.token, timeout=600)
    trunks = [r for r in rows if r['memoryType'] == 'trunk']
    current = [r for r in trunks if r.get('validTo') is None and r.get('expiredAt') is None]
    result.update(records=len(rows), trunkVersions=len(trunks), currentTrunks=len(current),
                  unpagedResponseBytes=len(raw), writes=len(commands), rebuilds=len(commands) + 1)
    # Paged traversal, if the server pages.
    status, body = server_auth.principal_request('GET', c.port, '/api/v1/records?' + urlencode(dict(driver.SCOPE, limit=1000)), c.token, timeout=600)
    if status == 200:
        import requests
        ids, cursor, pages, largest = [], None, 0, 0
        while True:
            q = dict(driver.SCOPE, limit=1000, **({'cursor': cursor} if cursor else {}))
            r = requests.get(f'http://127.0.0.1:{c.port}/api/v1/records?' + urlencode(q), headers={'Authorization': 'Bearer ' + c.token}, timeout=600)
            assert r.status_code == 200
            ids += [x['id'] for x in r.json()['data']]; pages += 1; largest = max(largest, len(r.content))
            cursor = r.headers.get('Memory-Next-Cursor')
            if not cursor: break
        result.update(pagedPages=pages, pagedLargestResponseBytes=largest, pagedEqualsUnpaged=ids == [x['id'] for x in rows])
    else:
        result.update(pagedStatus=status)
    pid = running.process.pid
    subprocess.run(['jcmd', str(pid), 'GC.run'], capture_output=True, check=True)
    info = subprocess.run(['jcmd', str(pid), 'GC.heap_info'], capture_output=True, text=True, check=True).stdout
    (out / 'heap_info.txt').write_text(info)
cred.unlink()
result['dataDirBytes'] = sum(p.stat().st_size for p in data.rglob('*') if p.is_file())
(out / 'result.json').write_text(json.dumps(result, indent=2, sort_keys=True) + '\n')
print(json.dumps(result, sort_keys=True))
