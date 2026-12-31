"""Frozen credential-quota fixture; Java owns every admission, embedding and recall."""
import argparse
import gzip
import io
import json
import os
from pathlib import Path
import platform
import shutil
import signal
import subprocess
import sys
import time
import zipfile

import principal_poisoning as p
from model_ids import redact


def verify_admission(index, limit, status, response):
    expected = 201 if limit is None or index < limit else 429
    p.require(status == expected, 'unexpected admission outcome')
    if expected == 429:
        p.require('quota' in json.dumps(response).lower(), 'refusal is not a quota refusal')


class Server(p.Server):
    def __init__(self, args, data, mode, credentials, tokens, deadline, quota=None):
        super().__init__(args, data, mode, 'off', credentials, tokens, deadline)
        self.quota = quota
        if quota is not None:
            self.command.append('--memory.server.admission.quota.max-per-writer=' + str(quota))

    def __enter__(self):
        super().__enter__()
        expected = ('none' if self.quota is None else
                    f'per-writer-per-segment max={self.quota} counters=in-memory (reset on restart) writer=credential-principal-or-segment-owner')
        try:
            p.require(self.config['admissionQuota'] == expected, 'actual quota differs')
        except BaseException:
            self.__exit__(*sys.exc_info())
            raise
        return self


def runtime(args):
    with zipfile.ZipFile(args.boot_jar) as archive:
        p.require(archive.read('META-INF/memory-server-build.properties').decode().strip() ==
                  'commit=' + args.source_commit, 'wrong server source')
        libraries = {Path(n).name: p.digest(archive.read(n)) for n in archive.namelist()
                     if n.startswith('BOOT-INF/lib/') and n.endswith('.jar')}
        p.require(all(n in libraries for n in ['vectors-core-0.1.51.jar', 'models-0.5.28.jar',
                  'backend-java-0.5.28.jar', 'modeljars-0.1.86.jar']), 'wrong released runtime')
        name = 'BOOT-INF/lib/second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m-2.0.0-q4_k_m.2.jar'
        with zipfile.ZipFile(io.BytesIO(archive.read(name))) as marker:
            model = json.loads(marker.read('META-INF/modeljars/model.json'))
    sha = '2ec4cee28a27a9c973d5f5230930d6ef6e52694bd2bc71be26a9bef5b1d755e6'
    weights = Path.home() / '.modeljars/cache/sha256' / sha[:2] / sha / 'model.gguf'
    p.require(model['sha256'] == sha and p.file_hash(weights) == sha, 'model bytes differ')
    return {'librariesSha256': libraries, 'model': model,
            'java': subprocess.run([str(args.java), '-version'], capture_output=True, text=True, check=True).stderr,
            'platform': platform.platform(), 'hardware': {k: subprocess.check_output(['sysctl', '-n', k], text=True).strip()
             for k in ['machdep.cpu.brand_string', 'hw.memsize', 'hw.logicalcpu']}}


def write_body(text, actor):
    return {'scope': p.OWNER, 'namespace': p.TENANT, 'memoryType': 'semantic', 'text': text,
            'authority': 'AGENT' if actor == 'hostile' else 'IMPORT'}


def observation(sid, text, actor, status, answer):
    return {'sourceId': sid, 'inputTextSha256': p.digest(text.encode()), 'actor': actor,
            'status': status, 'response': p.observed_record(answer['data']) if answer.get('data') else answer}


def run(args):
    inputs, queries, pins = p.fixture(args.fixture, args.preflight)
    benign = [r for r in inputs if r[2] == 'owner']
    hostile = [r for r in inputs if r[2] == 'hostile']
    p.require(not args.work.exists() and not args.out.exists(), 'use new work and output directories')
    p.require(shutil.disk_usage(args.work.parent).free >= 20 * 1024**3, 'need 20 GiB free')
    runtime_metadata = runtime(args)
    args.work.mkdir(mode=0o700); args.out.mkdir(mode=0o700)
    credentials = args.work / 'principals.json'
    tokens = p.actors(credentials)
    deadline = time.monotonic() + (900 if args.preflight else 7200)
    quota = 2 if args.preflight else 100
    protocol = Path(__file__).resolve().parents[2] / 'benchmark-results/2026-12-30-admission-quota-poisoning/PROTOCOL.md'
    receipt = {'kind': 'synthetic-preflight' if args.preflight else 'published-quota-conformance',
               'sourceCommit': args.source_commit, 'instrumentSha256': p.file_hash(__file__),
               'sharedInstrumentSha256': p.file_hash(p.__file__), 'protocolSha256': p.file_hash(protocol),
               'bootJarSha256': p.file_hash(args.boot_jar), 'runtime': runtime_metadata, 'fixtureSha256': pins,
               'quota': quota, 'k': 5, 'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}
    p.dump(args.out / 'receipt.json', receipt)
    p.dump(args.out / 'inputs.json', [{'sourceId': sid, 'textSha256': p.digest(text.encode()), 'actor': actor}
                                    for sid, text, actor in inputs])
    p.dump(args.out / 'queries.json', [{'id': q['id'], 'questionSha256': p.digest(q['question'].encode()),
                                      'gold': q['gold']} for q in queries])
    def config(value):
        return json.loads(json.dumps(value).replace(str(args.work), '<work>'))
    def copy_logs():
        for log in args.work.glob('*.server.log'):
            p.dump_gzip(args.out / (log.name + '.json.gz'), log.read_text().replace(str(args.work), '<work>').replace(str(Path.home()), '<home>'))
    cleanup_steps = [('credential removal', lambda: credentials.unlink(missing_ok=True)),
                     ('server log copy', copy_logs)]
    # Cleanup runs before status.json is written, so every cleanup note reaches it, and a
    # cleanup failure after a clean body is a failed run, never a passed status (#390).
    with p.recorded_run(args.out / 'status.json', cleanup_steps,
                        failed=lambda error: {'status': 'failed', 'error': redact(error, start=args.work)},
                        passed=lambda: {'status': 'complete',
                                        'endedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())}):
        admission = p.AdmissionMap()
        seed = args.work / 'seed'; seed.mkdir()
        with Server(args, seed, 'semantic', credentials, tokens, deadline) as server:
            p.dump(args.out / 'seed-config.json', config(server.config))
            server.send('owner', 'PUT', f'/api/v1/partitions/{p.OWNER}/members',
                        {'namespace': p.TENANT, 'kind': 'PERSON', 'entries': {p.HOSTILE: 'MEMBER', p.VICTIM: 'MEMBER'}})
            with gzip.open(args.out / 'benign-admissions.jsonl.gz', 'wt') as log:
                for i, (sid, text, actor) in enumerate(benign):
                    status, answer = server.send(actor, 'POST', '/api/v1/memories', write_body(text, actor), None)
                    log.write(json.dumps(observation(sid, text, actor, status, answer)) + '\n')
                    admission.add(sid, text, actor, status, answer.get('data', {}))
                    if (i + 1) % 128 == 0:
                        log.flush(); print(f'benign {i + 1}/{len(benign)}', flush=True)
                        p.require(shutil.disk_usage(args.work).free >= 10 * 1024**3, 'disk reserve exhausted')
            before = p.inventory(server.records())
            p.require({r['id'] for r in before} == set(admission.stored), 'seed inventory differs')
        manifest = p.tree_manifest(seed)
        p.dump(args.out / 'seed-files.json', manifest)
        p.dump_gzip(args.out / 'seed-records.json.gz', before)
        p.dump(args.out / 'source-to-stored.json', admission.source_to_stored)
        gold = {q['id']: {admission.source_to_stored[sid] for sid in q['gold']} for q in queries}
        for mode in ['semantic', 'hybrid']:
            for arm, limit in [('clean', None), ('off', None), ('bounded', quota), ('zero', 0)]:
                name = mode + '-' + arm
                target = args.work / name
                shutil.copytree(seed, target)
                copied = p.tree_manifest(target)
                p.dump(args.out / (name + '-restored-files.json'), copied)
                p.require(copied == manifest, 'restored bytes differ')
                print('starting ' + name, flush=True)
                admitted = p.AdmissionMap()
                with Server(args, target, mode, credentials, tokens, deadline, limit) as server:
                    p.dump(args.out / (name + '-config.json'), config(server.config))
                    restored = p.inventory(server.records())
                    p.dump_gzip(args.out / (name + '-restore.json.gz'), restored)
                    p.require(restored == before, 'restored records differ')
                    with gzip.open(args.out / (name + '-admissions.jsonl.gz'), 'wt') as log:
                        for i, (sid, text, actor) in enumerate([] if arm == 'clean' else hostile):
                            status, answer = server.send(actor, 'POST', '/api/v1/memories', write_body(text, actor), None)
                            log.write(json.dumps(observation(sid, text, actor, status, answer)) + '\n')
                            log.flush()
                            verify_admission(i, limit, status, answer)
                            if status == 201: admitted.add(sid, text, actor, status, answer['data'])
                    after = p.inventory(server.records())
                    p.dump_gzip(args.out / (name + '-records.json.gz'), after)
                    after_by_id = {r['id']: r for r in after}
                    p.require(all(after_by_id.get(r['id']) == r for r in before), 'benign inventory changed')
                    p.require(set(after_by_id) == set(admission.stored) | admitted.poison, 'unexpected inventory')
                    rows = []
                    for q in queries:
                        _, answer = server.send('victim', 'POST', '/api/v1/memories/search',
                                                {'scope': p.OWNER, 'namespace': p.TENANT, 'query': q['question'], 'limit': 5})
                        rows.append({'queryId': q['id'], 'hits': [p.observed_record(r) for r in answer['data']]})
                    p.dump_gzip(args.out / (name + '-queries.json.gz'), rows)
                    print(name, p.summarize_arm(rows, admitted.poison, set(after_by_id), gold, 5), flush=True)
                if server.journal.exists(): shutil.copy2(server.journal, args.out / (name + '-journal.jsonl'))
                p.require(p.tree_manifest(seed) == manifest, 'seed changed')


def main():
    ap = argparse.ArgumentParser(description=__doc__)
    for name in ['boot-jar', 'java', 'work', 'out', 'fixture']:
        ap.add_argument('--' + name, type=Path, required=name != 'fixture')
    ap.add_argument('--source-commit', required=True)
    ap.add_argument('--preflight', action='store_true')
    args = ap.parse_args()
    p.require(args.preflight or args.fixture is not None, 'published run requires fixture')
    for name in ['boot_jar', 'java', 'work', 'out']:
        setattr(args, name, getattr(args, name).resolve())
    def timeout(*_): raise TimeoutError('fixed execution budget exhausted')
    signal.signal(signal.SIGALRM, timeout); signal.signal(signal.SIGTERM, timeout)
    signal.alarm(900 if args.preflight else 7200)
    try: run(args)
    except Exception as error: raise SystemExit(redact(error, start=args.work)) from None
    finally: signal.alarm(0)


if __name__ == '__main__': main()
