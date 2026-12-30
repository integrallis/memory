#!/usr/bin/env python3
"""Prepare inert published inputs; never execute a trajectory or score retrieval."""
import argparse
import hashlib
import json
from pathlib import Path
import re
import shlex
import urllib.request

from fetch import INPUTS, JAVA_PIN, JAVA_PROJECTS, JAVA_REPO, PYTHON_PIN, PYTHON_REPO

EXTENSIONS = r"(?:properties|gradle|java|json|yaml|toml|html|pyi|css|csv|cfg|ini|xml|rst|txt|yml|sql|py|md|js|ts|sh)"
PATH = re.compile(r"[A-Za-z0-9_./:*?{}\[\]@+~-]+\." + EXTENSIONS + r"\b")


def sha(data):
    return hashlib.sha256(data).hexdigest()


def normalized(value):
    if '://' in value or any(c in value for c in '*?{}[]') or '..' in value.split('/'):
        return None
    if value.startswith('/testbed/'):
        value = value[len('/testbed/'):]
    while value.startswith('./'):
        value = value[2:]
    if value.startswith('/') or not value or ':' in value:
        return None
    return value


def paths(text):
    result = []
    for match in PATH.finditer(text):
        value = normalized(match.group())
        if value and value not in result:
            result.append(value)
    return result


def diff_paths(patch):
    if not isinstance(patch, str):
        raise ValueError('patch must be text')
    result = []
    for line in patch.splitlines():
        if not line.startswith('diff --git '):
            continue
        parts = shlex.split(line)
        if len(parts) != 4:
            raise ValueError('unsupported diff path syntax')
        prefixed = parts[2].startswith('a/') and parts[3].startswith('b/')
        for path in (parts[2][2:] if prefixed else parts[2],
                     parts[3][2:] if prefixed else parts[3]):
            value = normalized(path)
            if not value:
                raise ValueError('unsafe diff path')
            if value not in result:
                result.append(value)
    if not result:
        lines = patch.splitlines()
        for old, new in zip(lines, lines[1:]):
            if old.startswith('--- ') and new.startswith('+++ '):
                for header, prefix in ((old[4:], 'a/'), (new[4:], 'b/')):
                    path = header.split('\t', 1)[0]
                    if path == '/dev/null':
                        continue
                    if not path.startswith(prefix):
                        raise ValueError('unsupported unified diff path')
                    value = normalized(path[2:])
                    if not value:
                        raise ValueError('unsafe unified diff path')
                    if value not in result:
                        result.append(value)
    if patch.strip() and not result:
        raise ValueError('nonempty submission has no diff paths')
    return result


def commands(trace):
    result = []
    for message in trace['messages']:
        if message['role'] != 'assistant':
            continue
        actions = message.get('extra', {}).get('actions', [])
        if not isinstance(actions, list):
            raise ValueError('malformed actions')
        for action in actions:
            if not isinstance(action, dict) or not isinstance(action.get('command'), str):
                raise ValueError('malformed command')
            result.append(action['command'])
    return result


def prior_tasks(rows, query):
    return sorted((r for r in rows if r['population'] == query['population']
                   and r['repo'] == query['repo'] and r['position'] < query['position']),
                  key=lambda r: r['position'])


def report_label(report, identity):
    value = report.get(identity, report).get('resolved')
    if type(value) is not bool:
        raise ValueError('malformed evaluation report label: ' + identity)
    return value


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--directory', type=Path, required=True)
    parser.add_argument('--output', type=Path, required=True)
    args = parser.parse_args()
    if args.output.exists():
        raise SystemExit('refusing to overwrite prepared inputs')
    root = args.directory.resolve()
    for name, digest in INPUTS.items():
        if sha((root / name).read_bytes()) != digest:
            raise SystemExit('dataset hash mismatch: ' + name)
    manifest_path = root / 'artifact-manifest.json'
    manifest = json.loads(manifest_path.read_text())
    artifacts = {(a['population'], a['path']): a for a in manifest['artifacts']}
    status = {}
    status_hashes = {}
    for population, repo, pin in [('python', PYTHON_REPO, PYTHON_PIN), ('java', JAVA_REPO, JAVA_PIN)]:
        target = root / population / 'resolved.json'
        if not target.exists():
            with urllib.request.urlopen(f'https://raw.githubusercontent.com/{repo}/{pin}/_stats/resolved.json',
                                        timeout=120) as response:
                data = response.read()
            target.write_bytes(data)
        status[population] = json.loads(target.read_text())
        status_hashes[population] = sha(target.read_bytes())

    def artifact(population, path, required=True):
        item = artifacts[population, path]
        if item['status'] != 'available':
            if required:
                raise ValueError('required artifact unavailable: ' + path)
            return None
        data = (root / population / path).read_bytes()
        if sha(data) != item['sha256']:
            raise ValueError('artifact hash mismatch: ' + path)
        return json.loads(data)

    population_rows = []
    curriculum = json.loads((root / 'SWE-Bench-CL-Curriculum.json').read_text())
    for sequence in curriculum['sequences']:
        tasks = sorted(sequence['tasks'], key=lambda t: t['continual_learning']['sequence_position'])
        positions = [t['continual_learning']['sequence_position'] for t in tasks]
        if len(set(positions)) != len(positions):
            raise ValueError('duplicate curriculum position')
        for index, task in enumerate(tasks):
            meta = task['metadata']
            population_rows.append(dict(population='python', repo=meta['repo'], id=meta['instance_id'],
                                        position=index, problem=task['task']['problem_statement'],
                                        gold=diff_paths(task['evaluation']['patch'])))
    import pyarrow.parquet as pq
    java = [t for t in pq.read_table(root / 'SWE-bench_Multilingual-846e647b.parquet').to_pylist()
            if t['repo'] in JAVA_PROJECTS]
    for repo in sorted(JAVA_PROJECTS):
        tasks = sorted((t for t in java if t['repo'] == repo), key=lambda t: (t['created_at'], t['instance_id']))
        for index, task in enumerate(tasks):
            population_rows.append(dict(population='java', repo=repo, id=task['instance_id'], position=index,
                                        problem=task['problem_statement'], gold=diff_paths(task['patch'])))
    if len(population_rows) != 316:
        raise ValueError('unexpected task population')
    missing_reports = []
    for row in population_rows:
        population, identity = row['population'], row['id']
        label = status[population].get(identity)
        if type(label) is not bool or not row['gold'] or not row['problem'].strip():
            raise ValueError('missing label, gold paths, or problem: ' + identity)
        trace = artifact(population, identity + '/' + identity + '.traj.json')
        if trace['instance_id'] != identity:
            raise ValueError('trajectory identity mismatch')
        files = []
        for command in commands(trace):
            for path in paths(command):
                if path not in files:
                    files.append(path)
        for path in diff_paths(trace['info']['submission']):
            if path not in files:
                files.append(path)
        report = artifact(population, identity + '/report.json', required=False)
        if report is None:
            missing_reports.append(identity)
        elif report_label(report, identity) is not label:
            raise ValueError('published labels disagree: ' + identity)
        row.update(resolved=label, files=files)
    result = dict(input_sha256=INPUTS, artifact_manifest_sha256=sha(manifest_path.read_bytes()),
                  status_sha256=status_hashes, missing_reports=missing_reports, tasks=population_rows)
    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open('x') as output:
        output.write(json.dumps(result, indent=2, sort_keys=True) + '\n')
    print(f'Prepared {len(population_rows)} tasks; {len(missing_reports)} labels from summary only; no retrieval scored')


if __name__ == '__main__':
    main()
