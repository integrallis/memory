"""HTTP workload driver; no embedding, retrieval or trunk implementation lives here."""
import argparse
import concurrent.futures
import hashlib
import http.client
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import threading
import time
from urllib.parse import urlencode, quote

import principal_poisoning as p
import server_auth
import trunk_workload
from trunk_latency_report import require, summarize

OWNER, TENANT = 'trunk-owner', 'trunk-latency'
# GET /records page size for the state check (#840 caps a page at 1000) and a bound on pages, so a
# server that never stops issuing cursors fails the check instead of looping.
INVENTORY_PAGE = 1000
MAX_INVENTORY_PAGES = 10_000
SCOPE = {'userId': OWNER, 'namespace': TENANT}


def canonical(value):
    return json.dumps(value, sort_keys=True, separators=(',', ':'), ensure_ascii=False).encode()


def digest(value):
    return hashlib.sha256(value).hexdigest()


def dump(path, value):
    path.write_bytes(canonical(value) + b'\n')


class Client:
    def __init__(self, port, token, remaining):
        self.port, self.token, self.remaining = port, token, remaining

    def request(self, method, path, body=None):
        encoded = None if body is None else canonical(body)
        timeout = min(600, self.remaining())
        require(timeout > 0, 'execution budget exhausted')
        start = time.monotonic_ns()
        status, raw = server_auth.principal_request(method, self.port, path, self.token,
                                                   body=encoded, timeout=timeout)
        end = time.monotonic_ns()
        row = {'method': method, 'path': path, 'startNs': start, 'endNs': end, 'status': status,
               'requestSha256': digest(encoded or b''), 'responseSha256': digest(raw)}
        return row, json.loads(raw)

    def write(self, command, stored):
        path = '/api/v1/memories/semantic/' + quote(stored, safe='')
        body = None
        if command['method'] == 'PUT':
            body = dict(SCOPE, text=command['updatedText'], memoryType='semantic', authority='HUMAN')
        else:
            path += '?' + urlencode(SCOPE)
        row, value = self.request(command['method'], path, body)
        row.update({k: command[k] for k in ['id', 'ordinal', 'phase']})
        row.update(storedId=stored, returnedId=(value.get('data') or {}).get('id'))
        return row

    def rebuild(self):
        row, value = self.request('POST', '/api/v1/memories/trunks', SCOPE)
        row['ids'] = value.get('data')
        return row

    def records(self):
        """Every stored version, read page by page (#840, AMENDMENT-paged-inventory.md).

        Attempt 3's single unpaged read ran the server out of heap; the pages follow the server's
        Memory-Next-Cursor header until it is absent, and their concatenation is the inventory.
        """
        out, cursor, pages = [], None, 0
        while True:
            query = dict(SCOPE, limit=INVENTORY_PAGE, **({'cursor': cursor} if cursor else {}))
            timeout = min(600, self.remaining())
            require(timeout > 0, 'execution budget exhausted')
            status, raw, headers = server_auth.principal_request(
                'GET', self.port, '/api/v1/records?' + urlencode(query), self.token,
                timeout=timeout, with_headers=True)
            require(status == 200, 'record inventory failed')
            out.extend(json.loads(raw)['data'])
            pages += 1
            require(pages <= MAX_INVENTORY_PAGES, 'record inventory did not end')
            cursor = headers.get('memory-next-cursor')
            if not cursor:
                return out


class Server:
    stop_grace_seconds = 30

    def __init__(self, java, jar, data, log, credentials, token, deadline):
        with socket.socket() as sock:
            sock.bind(('127.0.0.1', 0))
            port = sock.getsockname()[1]
        self.client = Client(port, token, lambda: deadline - time.monotonic())
        self.log_path, self.process, self.log = log, None, None
        self.command = [str(java), '--add-modules=jdk.incubator.vector',
                        '--enable-native-access=ALL-UNNAMED', '-Xmx8g', '-jar', str(jar),
                        '--server.address=127.0.0.1', f'--server.port={port}']
        options = {'auth': 'principals', 'principals.file': str(credentials), 'data-dir': str(data),
                   'embedder': 'minilm', 'embedder-workers': '2', 'index': 'vectors',
                   'facts.enabled': 'false', 'trunk.strategy': 'fixed', 'trunk.max-hops': '3',
                   'trunk.max-claims': '40'}
        self.command.extend(f'--memory.server.{k}={v}' for k, v in options.items())

    def __enter__(self):
        self.log = self.log_path.open('x')
        env = {k: os.environ[k] for k in ['PATH', 'HOME', 'JAVA_HOME', 'TMPDIR'] if k in os.environ}
        try:
            self.process = subprocess.Popen(self.command, env=env, stdout=self.log, stderr=subprocess.STDOUT)
            deadline = time.monotonic() + 180
            while time.monotonic() < deadline:
                require(self.process.poll() is None, 'server exited: ' + self.log_path.name)
                try:
                    row, value = self.client.request('GET', '/api/v1/config')
                    require(row['status'] == 200, 'config request failed')
                    self.config = value['data']
                    require(self.config.get('trunks') == 'strategy=fixed maxHops=3 maxClaims=40',
                            'trunk configuration differs')
                    require(self.config.get('embedder') == 'minilm' and self.config.get('facts') == 'false'
                            and self.config.get('identity') == 'credential', 'inference/identity differs')
                    require(self.config.get('index') == 'VectorCollectionIndex', 'unexpected index')
                    return self
                except (ConnectionError, http.client.HTTPException, socket.timeout):
                    time.sleep(.25)
            raise TimeoutError('startup budget exhausted')
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise

    def stop(self):
        if self.process is not None and self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=self.stop_grace_seconds)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait(timeout=10)
                raise TimeoutError('server did not stop cleanly; seed unqualified')

    def close_log(self):
        if self.log is not None:
            self.log.close()

    def __exit__(self, _kind, primary, _traceback):
        # A forced shutdown after a failure is a note on that failure, never its replacement (#390).
        p.cleanup(primary, [('server shutdown', self.stop), ('server log close', self.close_log)])
        return False


def credentials(path):
    key, secret = secrets.token_urlsafe(9), secrets.token_urlsafe(32)
    body = {'principals': [{'id': OWNER, 'type': 'user', 'tenants': [TENANT], 'authorities': ['HUMAN'],
                            'keyId': key, 'secretSha256': digest(secret.encode())}]}
    with open(path, 'x', opener=lambda p, flags: os.open(p, flags, 0o600)) as output:
        json.dump(body, output)
    return f'mem_{key}_{secret}'


def seed(client, claims, out):
    mapping = {}
    with (out / 'admission.jsonl').open('x') as log:
        for claim in claims:
            body = dict(SCOPE, memoryType='semantic', authority='HUMAN',
                        **{k: claim[k] for k in ['text', 'subject', 'predicate', 'object']})
            row, value = client.request('POST', '/api/v1/memories', body)
            row['sourceId'] = claim['id']
            row['response'] = value
            log.write(canonical(row).decode() + '\n'); log.flush()
            record = value.get('data') or {}
            require(row['status'] == 201 and record.get('text') == claim['text'], 'seed input refused/rewritten')
            stored = record.get('id')
            require(isinstance(stored, str) and stored and stored not in mapping.values(),
                    'missing or aliased seed record')
            mapping[claim['id']] = stored
    rebuild = client.rebuild()
    dump(out / 'initial-rebuild.json', rebuild)
    require(rebuild['status'] == 200 and rebuild['ids'], 'initial trunk build failed or empty')
    records = client.records()
    dump(out / 'seed-records.json', records)
    verify_state(claims, mapping, [], records)
    dump(out / 'mapping.json', mapping)
    return mapping


def verify_state(claims, mapping, writes, records):
    by_id = {r['id']: r for r in records}
    require(len(by_id) == len(records), 'duplicate inventory IDs')
    require(set(mapping) == {c['id'] for c in claims}, 'missing seed mapping')
    require(set(mapping.values()) <= set(by_id), 'missing seeded history')
    deleted, replaced = set(), set()
    for row in writes:
        old = mapping[row['id']]
        require(by_id[old].get('validTo') is not None, 'mutated record remains current')
        if row['method'] == 'DELETE':
            deleted.add(old)
        else:
            new = row['returnedId']
            require(new in by_id and by_id[new].get('validTo') is None, 'replacement missing or retired')
            replaced.add(new)
    current = [r for r in records if r['memoryType'] == 'trunk' and
               r.get('validTo') is None and r.get('expiredAt') is None]
    require(current, 'no current trunks')
    sources = set()
    for trunk in current:
        references = set(filter(None, trunk.get('metadata', {}).get('derivedFrom', '').split(',')))
        require(references and references <= set(by_id), 'missing trunk source')
        require(not references & deleted, 'deleted claim remains a current trunk source')
        sources.update(references)
    # Superseded sources may legitimately remain as labelled history, but their replacement
    # must be reachable too. Deletion must remove the source entirely.
    require(replaced <= sources, 'replacement absent from current trunks')
    require((set(mapping.values()) - deleted) <= sources, 'surviving claim absent from current trunks')
    return {'currentTrunks': len(current), 'sourceCoverage': len(sources),
            'deletedClaims': len(deleted), 'replacementClaims': len(replaced)}


def verify_content(claims, mapping, writes, records):
    by_id = {r['id']: r for r in records}
    by_source = {c['id']: c for c in claims}
    for source, identifier in mapping.items():
        require(by_id[identifier]['text'] == by_source[source]['text'], 'original text changed')
    for row in writes:
        if row['method'] == 'PUT':
            record, claim = by_id[row['returnedId']], by_source[row['id']]
            require(record['text'] == claim['updatedText'], 'replacement text differs')
            for key in ['subject', 'predicate', 'object']:
                original = by_id[mapping[row['id']]]['metadata'].get(key)
                require(original and record['metadata'].get(key) == original, 'PUT changed structured claim')
            require(record['metadata']['object'] == claim['object'], 'original claim target differs')


def execute(client, commands, mapping, out, contended):
    stop, entered = threading.Event(), threading.Event()
    writes, rebuilds = [], []
    def maintenance():
        with (out / 'rebuilds.jsonl').open('x') as log:
            while not stop.is_set():
                entered.set()
                row = client.rebuild()
                rebuilds.append(row)
                log.write(canonical(row).decode() + '\n'); log.flush()
                require(row['status'] == 200 and row['ids'], 'concurrent rebuild failed')
    with concurrent.futures.ThreadPoolExecutor(max_workers=1) as pool:
        future = pool.submit(maintenance) if contended else None
        try:
            if future:
                require(entered.wait(timeout=10), 'rebuild worker did not start')
            with (out / 'writes.jsonl').open('x') as log:
                for command in commands:
                    if future and future.done():
                        future.result()
                        raise ValueError('rebuild worker stopped early')
                    row = client.write(command, mapping[command['id']])
                    writes.append(row)
                    log.write(canonical(row).decode() + '\n'); log.flush()
                    require(row['status'] == 200, 'write failed; see retained receipt')
        finally:
            stop.set()
            if future:
                future.result(timeout=max(1, client.remaining()))
    if not contended:
        (out / 'rebuilds.jsonl').touch(exist_ok=False)
    return writes, rebuilds


def control(args):
    # Constructed facts test endpoint/state/concurrency only. Never publish these latencies.
    claims = trunk_workload.derive([{'case_id': 1, 'requested_rewrite': [
        {'subject': f'Functional subject {i}', 'relation_id': 'P1', 'prompt': '{} is located in',
         'question': f'Where is Functional subject {i}?',
         'target_true': {'str': 'Control region'}, 'target_new': {'str': 'Unused counterfactual'}}
        for i in range(32)]}])
    commands = trunk_workload.trace(claims, warmup=2, measured=6)
    args.out.mkdir(parents=True, exist_ok=False)
    args.work.mkdir(parents=True, exist_ok=False)
    credential_path = args.work / 'credentials.json'
    token = credentials(credential_path)
    deadline = time.monotonic() + 600
    def server(data, name):
        return Server(args.java, args.boot_jar, data, args.out / (name + '.log'),
                      credential_path, token, deadline)
    try:
        seed_dir = args.work / 'seed'
        with server(seed_dir, 'seed') as running:
            mapping = seed(running.client, claims, args.out)
            dump(args.out / 'config.json', running.config)
        results = []
        for arm in ['baseline', 'contended']:
            out = args.out / arm; out.mkdir()
            data = args.work / arm
            shutil.copytree(seed_dir, data)
            with server(data, arm) as running:
                writes, rebuilds = execute(running.client, commands, mapping, out, arm == 'contended')
                records = running.client.records()
                dump(out / 'records.json', records)
                state = verify_state(claims, mapping, writes, records)
                verify_content(claims, mapping, writes, records)
                summary = summarize(commands, writes, rebuilds, contended=arm == 'contended', minimum_overlap=1)
                results.append({'arm': arm, 'state': state, 'instrumentSummary': summary})
        dump(args.out / 'control.json', {'status': 'pass', 'kind': 'functional-only-no-latency-claim',
                                         'trace': commands, 'results': results})
    finally:
        p.cleanup(sys.exception(), [('credential removal', lambda: credential_path.unlink(missing_ok=True))])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--java', type=Path, required=True)
    parser.add_argument('--boot-jar', type=Path, required=True)
    parser.add_argument('--work', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    control(args)


if __name__ == '__main__':
    main()
