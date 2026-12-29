#!/usr/bin/env python3
"""Resolve every publication independently with Maven and Gradle, then run the demo.

Adapted from ModelJars scripts/verify-maven-runtime.py. Uses fresh resolver caches and
explicit repositories; --repository qualifies staging, --central qualifies publication.
Neither mode publishes anything. Logs and graphs remain in --output on failure.
"""
import argparse
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
CENTRAL = 'https://repo.maven.apache.org/maven2'


def validate_graph(nodes, versions):
    for node in nodes:
        group, artifact = node['coordinate'].split(':')
        family = None
        if group == 'com.integrallis':
            if artifact.startswith('memory-'):
                family = 'memory'
            elif artifact.startswith('vectors'):
                family = 'vectors'
            elif artifact == 'models' or artifact.startswith(('models-', 'backend-')):
                family = 'models'
        elif group in ('org.modeljars', 'org.modeljars.composite'):
            family = 'modeljars'
        expected = versions.get(family)
        if 'SNAPSHOT' in node['version'].upper() or (expected and node['version'] != expected):
            raise ValueError(f"{node['coordinate']}:{node['version']} expected {expected or 'a release'}")


def compare_graphs(maven, gradle):
    def coordinates(nodes):
        return {(node['coordinate'], node['version']) for node in nodes}
    difference = coordinates(maven) ^ coordinates(gradle)
    if difference:
        raise ValueError(f'Maven and Gradle runtime graphs differ: {sorted(difference)}')


def run(command, directory, log):
    with log.open('w') as output:
        result = subprocess.run(command, cwd=directory, stdout=output, stderr=subprocess.STDOUT)
    if result.returncode:
        raise RuntimeError(f'{command[0]} exited {result.returncode}; see {log}')


def literal(value):
    # A JSON string is also a Groovy double-quoted string except for interpolation.
    return json.dumps(str(value)).replace('$', r'\$')


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    source = parser.add_mutually_exclusive_group(required=True)
    source.add_argument('--repository', type=Path)
    source.add_argument('--central', action='store_true')
    parser.add_argument('--manifest', type=Path, default=ROOT / 'build/release-publications.json')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--run-demo', action='store_true', help='Opens the real model; may download weights')
    args = parser.parse_args()
    publications = json.loads(args.manifest.read_text())
    if not publications or len({p['artifactId'] for p in publications}) != len(publications):
        raise ValueError('Empty or duplicate publication manifest')
    versions = {p['version'] for p in publications}
    if len(versions) != 1:
        raise ValueError('Mixed publication versions')
    version = versions.pop()
    if not re.fullmatch(r'[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9.-]+)?', version) or 'SNAPSHOT' in version.upper():
        raise ValueError('A non-snapshot candidate is required')
    for p in publications:
        if p['groupId'] != 'com.integrallis' or not re.fullmatch(r'memory-[a-z0-9-]+', p['artifactId']):
            raise ValueError('Unexpected publication coordinate')
    pins = dict(re.findall(r'^(vectors|models|modeljars)Version\s*=\s*(\S+)',
                          (ROOT / 'gradle.properties').read_text(), re.M))
    if set(pins) != {'vectors', 'models', 'modeljars'}:
        raise ValueError('Missing family pins')
    pins['memory'] = version
    out = args.output.resolve()
    out.mkdir(parents=True, exist_ok=False)
    repository = args.repository.resolve().as_uri() if args.repository else CENTRAL
    if args.repository:
        from verify_publication import staged_artifacts
        staged_artifacts(args.manifest, args.repository)
    # Exclude user/global Maven settings, init scripts and caches from this verification.
    with tempfile.TemporaryDirectory(prefix='memory-consumers-') as temporary:
        scratch = Path(temporary)
        settings = scratch / 'settings.xml'
        settings.write_text('<settings><mirrors><mirror><id>central-only</id>'
                            '<mirrorOf>external:*</mirrorOf><url>' + CENTRAL +
                            '</url></mirror></mirrors></settings>')
        maven = {}
        for p in publications:
            artifact = p['artifactId']
            case = out / artifact
            case.mkdir()
            project = ET.Element('project', xmlns='http://maven.apache.org/POM/4.0.0')
            for key, value in [('modelVersion', '4.0.0'), ('groupId', 'release.consumer'),
                               ('artifactId', artifact + '-consumer'), ('version', '1')]:
                ET.SubElement(project, key).text = value
            repo = ET.SubElement(ET.SubElement(project, 'repositories'), 'repository')
            ET.SubElement(repo, 'id').text = 'candidate'
            ET.SubElement(repo, 'url').text = repository
            dep = ET.SubElement(ET.SubElement(project, 'dependencies'), 'dependency')
            for key in ('groupId', 'artifactId', 'version'):
                ET.SubElement(dep, key).text = p[key]
            pom = case / 'pom.xml'
            ET.ElementTree(project).write(pom, encoding='utf-8', xml_declaration=True)
            tree = case / 'maven-graph.json'
            run(['mvn', '-B', '-s', str(settings), '-gs', str(settings), '-f', str(pom),
                 f'-Dmaven.repo.local={scratch}/maven-cache',
                 'org.apache.maven.plugins:maven-dependency-plugin:3.8.1:tree',
                 '-Dscope=runtime', '-DoutputType=json', f'-DoutputFile={tree}'], scratch, case / 'maven.log')
            nodes = []
            def visit(node):
                for child in node.get('children', []):
                    nodes.append(dict(coordinate=child['groupId'] + ':' + child['artifactId'], version=child['version']))
                    visit(child)
            visit(json.loads(tree.read_text()))
            validate_graph(nodes, pins)
            maven[artifact] = nodes
            print(f'{artifact}: Maven PASS', flush=True)

        consumer = scratch / 'gradle-consumer'
        shutil.copytree(ROOT / 'demos/released', consumer,
                        ignore=shutil.ignore_patterns('build', '.gradle'))
        # The demo itself always declares Central only. Staging injection is confined to this
        # generated qualification build and cannot silently fall back to a published Memory jar.
        init = scratch / 'qualification.init.gradle'
        filters = '; '.join(f"includeModule('com.integrallis', {literal(p['artifactId'])})" for p in publications)
        cases = []
        for p in publications:
            artifact = p['artifactId']
            cases.append(f"""
            def config = configurations.detachedConfiguration(
                dependencies.create('com.integrallis:{artifact}:{version}'))
            config.attributes.attribute(org.gradle.api.attributes.Usage.USAGE_ATTRIBUTE,
                objects.named(org.gradle.api.attributes.Usage, org.gradle.api.attributes.Usage.JAVA_RUNTIME))
            def nodes = config.resolvedConfiguration.resolvedArtifacts.collect {{
                [coordinate: it.moduleVersion.id.group + ':' + it.name,
                 version: it.moduleVersion.id.version,
                 sha256: java.security.MessageDigest.getInstance('SHA-256').digest(it.file.bytes).encodeHex().toString()]
            }}
            new File({literal(out / artifact / 'gradle-graph.json')}).text = groovy.json.JsonOutput.toJson(nodes)
            """)
        init.write_text(f"""
allprojects {{
    repositories {{
        exclusiveContent {{
            forRepository {{ maven {{ url = uri({literal(repository)}) }} }}
            filter {{ {filters} }}
        }}
    }}
    afterEvaluate {{
        repositories.each {{ repo ->
            if (!(repo instanceof org.gradle.api.artifacts.repositories.MavenArtifactRepository)
                || !(java.net.URI.create(repo.url.toString().replaceAll('/+$', '')) in
                    [java.net.URI.create({literal(repository.rstrip('/'))}), java.net.URI.create({literal(CENTRAL)})])) {{
                throw new GradleException('Unexpected consumer repository: ' + repo.name)
            }}
        }}
        tasks.register('verifyPublications') {{ doLast {{
            {''.join('{ ' + case + ' }\n' for case in cases)}
        }} }}
    }}
}}
""")
        shutil.copyfile(init, out / 'qualification.init.gradle')
        shutil.copytree(consumer, out / 'demo-source')
        command = [str(ROOT / 'gradlew'), '-p', str(consumer), '-g', str(scratch / 'gradle-cache'),
                   '-I', str(init), f'-PmemoryVersion={version}', '--no-daemon', '--console=plain',
                   '--max-workers=4', 'verifyPublications', 'build']
        run(command, scratch, out / 'gradle.log')
        results = {}
        for p in publications:
            artifact = p['artifactId']
            nodes = json.loads((out / artifact / 'gradle-graph.json').read_text())
            validate_graph(nodes, pins)
            compare_graphs(maven[artifact], nodes)
            results[artifact] = dict(maven=maven[artifact], gradle=nodes)
            print(f'{artifact}: Gradle PASS; Maven graph matches', flush=True)
        if args.run_demo:
            run(command[:-2] + ['run'], scratch, out / 'demo.log')
        (out / 'results.json').write_text(json.dumps(dict(versions=pins, repository=repository,
            demo='passed' if args.run_demo else 'compiled; not run', modules=results), indent=2) + '\n')


if __name__ == '__main__':
    main()
