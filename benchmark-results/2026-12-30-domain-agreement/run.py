"""Run the frozen production-domain screen; no inference, publication or overwrite."""
import argparse
import gzip
import hashlib
import json
from pathlib import Path
import platform
import subprocess
import time

from analysis import labels, patterns_from, require

RECORD = Path(__file__).resolve().parent
REPO = RECORD.parents[1]


def digest(path):
    with path.open('rb') as stream:
        return hashlib.file_digest(stream, 'sha256').hexdigest()


def write(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + '\n')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('mode', choices=['control', 'qualify'])
    parser.add_argument('--chunks', type=Path)
    parser.add_argument('--classpath', type=Path, required=True)
    parser.add_argument('--java-home', type=Path, required=True)
    parser.add_argument('--out', type=Path, required=True)
    args = parser.parse_args()
    if args.mode == 'qualify':
        require(not subprocess.check_output(['git', 'status', '--porcelain'], cwd=REPO), 'freeze source before observations')
    require(not args.out.exists(), 'use a new evidence directory')
    args.out.mkdir(parents=True)
    try:
        pins = json.loads((RECORD / 'inputs.json').read_text())
        write(args.out / 'receipt.json', {
            'kind': 'functional' if args.mode == 'control' else 'retrospective-domain-screen',
            'source': subprocess.check_output(['git', 'rev-parse', 'HEAD'], cwd=REPO, text=True).strip(),
            'protocolSha256': digest(RECORD / 'PROTOCOL.md'), 'inputsSha256': digest(RECORD / 'inputs.json'),
            'probeSha256': digest(RECORD / 'DomainProbe.java'),
            'analysisSha256': digest(RECORD / 'analysis.py'), 'platform': platform.platform(),
            'startedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime()),
            'javaVersion': subprocess.run([str(args.java_home / 'bin/java'), '-version'],
                                          capture_output=True, text=True, check=True).stderr.strip(),
            'runtimeJarsSha256': {Path(x).name: digest(Path(x)) for x in args.classpath.read_text().strip().split(':')
                                  if Path(x).is_file()}})
        if args.mode == 'control':
            claims = [dict(id=str(i), subject='s', predicate=p, object=o, singleValued=True)
                      for i, (p, o) in enumerate([('a', 'one'), ('b', 'one'), ('b', 'two'), ('c', 'two')])]
            cases = [dict(name='synthetic', claims=claims)]
        else:
            require(args.chunks is not None and digest(args.chunks) == pins['chunkSha256'], 'wrong source chunks')
            parser_path = RECORD / 'source-ground-truth.py'
            require(digest(parser_path) == pins['parserSha256'], 'source parser changed')
            source = json.loads(args.chunks.read_text())
            require(source['revision'] == '7ea066982b140a19337e17e60d45d4076e042faf', 'dataset revision changed')
            chunks = [chunk for context in source['contexts'] for chunk in context['chunks']]
            require(len(chunks) == 109, 'chunk population differs')
            with gzip.open(args.out / 'source-chunks.json.gz', 'wb') as target:
                target.write(args.chunks.read_bytes())
            cases = []
            for name, expected in pins['artifacts'].items():
                path = REPO / name
                require(digest(path) == expected, 'frozen extraction differs')
                rows = [json.loads(line) for line in path.read_text().splitlines()]
                require([row['chunk'] for row in rows] == list(range(20)), 'extraction population differs')
                cases.append(dict(name=name, **labels(rows, chunks, patterns_from(parser_path))))
        write(args.out / 'labels.json', cases)
        classes = args.out / 'classes'; classes.mkdir()
        classpath = args.classpath.read_text().strip()
        with (args.out / 'compile.log').open('w') as log:
            subprocess.run([str(args.java_home / 'bin/javac'), '-Werror', '-Xlint:all', '-cp', classpath,
                            '-d', str(classes), str(RECORD / 'DomainProbe.java')], check=True,
                           stdout=log, stderr=subprocess.STDOUT, timeout=120)
        with (args.out / 'probe.log').open('w') as log:
            subprocess.run([str(args.java_home / 'bin/java'), '--add-modules=jdk.incubator.vector',
                            '--enable-native-access=ALL-UNNAMED', '-Xmx2g', '-cp', str(classes) + ':' + classpath,
                            'DomainProbe', str(args.out / 'labels.json'), str(args.out / 'plans.json')],
                           check=True, stdout=log, stderr=subprocess.STDOUT, timeout=900)
        write(args.out / 'status.json', {'status': 'complete', 'endedUtc': time.strftime('%Y-%m-%dT%H:%M:%SZ', time.gmtime())})
    except BaseException as error:
        write(args.out / 'status.json', {'status': 'failed', 'errorType': type(error).__name__})
        raise


if __name__ == '__main__':
    main()
