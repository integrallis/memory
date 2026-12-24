#!/usr/bin/env python3
"""Check every allowlisted staged artifact; optionally confirm Portal state and Central bytes."""
import argparse
import base64
import hashlib
import json
import os
from pathlib import Path
import re
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

PORTAL = "https://central.sonatype.com/api/v1/publisher"
CENTRAL = "https://repo1.maven.org/maven2/"
SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar", ".module")


def staged_artifacts(manifest, staging):
    data = json.loads(Path(manifest).read_text())
    if not data or len({p["artifactId"] for p in data}) != len(data):
        raise ValueError("publication manifest is empty or contains duplicates")
    expected, files = set(), []
    for publication in data:
        group, name, version = (publication[k] for k in ("groupId", "artifactId", "version"))
        if group != "com.integrallis" or not re.fullmatch(r"memory-[a-z0-9-]+", name):
            raise ValueError("unexpected publication coordinate")
        if not re.fullmatch(r"[0-9]+\.[0-9]+\.[0-9]+(?:-[A-Za-z0-9]+(?:[.-][A-Za-z0-9]+)*)?", version) or "SNAPSHOT" in version.upper():
            raise ValueError("staging verification requires a non-snapshot candidate version")
        directory = Path(*group.split(".")) / name / version
        expected.add(directory)
        for suffix in SUFFIXES:
            relative = directory / (name + "-" + version + suffix)
            path = Path(staging) / relative
            if not path.is_file() or path.stat().st_size == 0:
                raise ValueError(f"missing or empty staged artifact: {relative}")
            files.append((relative.as_posix(), path))
        pom = ET.parse(Path(staging) / directory / (name + "-" + version + ".pom")).getroot()
        ns = {"m": "http://maven.apache.org/POM/4.0.0"}
        if tuple(pom.findtext("m:" + k, namespaces=ns) for k in ("groupId", "artifactId", "version")) != (group, name, version):
            raise ValueError(f"POM coordinate mismatch: {name}")
        for dependency in pom.findall(".//m:dependency", ns):
            dep_version = dependency.findtext("m:version", default="", namespaces=ns)
            if "SNAPSHOT" in dep_version.upper():
                raise ValueError(f"snapshot dependency in {name}")
        metadata = json.loads((Path(staging) / directory / (name + "-" + version + ".module")).read_text())
        if tuple(metadata.get("component", {}).get(k) for k in ("group", "module", "version")) != (group, name, version):
            raise ValueError(f"Gradle metadata coordinate mismatch: {name}")
        for variant in metadata.get("variants", []):
            for artifact in variant.get("files", []):
                filename = artifact.get("url", "")
                if not filename.startswith(name + "-" + version) or Path(filename).name != filename or not filename.endswith(".jar"):
                    raise ValueError(f"unexpected artifact reference in Gradle metadata: {name}")
                path = Path(staging) / directory / filename
                if not path.is_file() or path.stat().st_size == 0:
                    raise ValueError(f"Gradle metadata references missing or empty artifact: {filename}")
            for dependency in variant.get("dependencies", []):
                if "SNAPSHOT" in json.dumps(dependency.get("version", {})).upper():
                    raise ValueError(f"snapshot dependency in Gradle metadata: {name}")
        for path in sorted((Path(staging) / directory).glob("*.jar")):
            relative = path.relative_to(staging).as_posix()
            if not path.name.startswith(name + "-" + version) or path.stat().st_size == 0:
                raise ValueError(f"unexpected or empty staged artifact: {relative}")
            if relative not in {item[0] for item in files}:
                files.append((relative, path))
    actual = {p.parent.relative_to(staging) for p in Path(staging).rglob("*.pom")}
    if actual != expected:
        raise ValueError("staging contains missing, extra or stale publication versions")
    payloads = {p.relative_to(staging).as_posix() for p in Path(staging).rglob("*") if p.is_file() and p.suffix in {".jar", ".pom", ".module"}}
    if payloads != {relative for relative, _ in files}:
        raise ValueError("staging contains an artifact outside the publication manifest")
    return files


def read_url(url, token=None, timeout=60):
    headers = {"User-Agent": "integrallis-memory-release"}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(url, headers=headers, method="POST" if token else "GET")
    with urllib.request.urlopen(request, timeout=timeout) as response:
        return response.read()


def await_published(deployment_id, token, read=read_url, sleep=time.sleep, attempts=120):
    if not re.fullmatch(r"[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}", deployment_id):
        raise ValueError("missing or invalid JReleaser deployment ID")
    for attempt in range(attempts):
        response = json.loads(read(PORTAL + "/status?id=" + deployment_id, token))
        state = response.get("deploymentState")
        if state not in {"PENDING", "VALIDATING", "VALIDATED", "PUBLISHING", "PUBLISHED"}:
            raise ValueError("Central deployment failed or returned an unknown state")
        print(f"Central deployment state: {state} ({attempt + 1}/{attempts})", flush=True)
        if state == "PUBLISHED":
            return
        if attempt + 1 < attempts:
            sleep(30)
    raise ValueError("Central deployment did not reach PUBLISHED within the deadline")


def verify_central(files, read=read_url):
    observations = []
    for relative, local in files:
        body = read(CENTRAL + relative)
        digest = hashlib.sha256(body).hexdigest()
        if digest != hashlib.sha256(local.read_bytes()).hexdigest():
            raise ValueError(f"Central bytes differ from staging: {relative}")
        signature = read(CENTRAL + relative + ".asc")
        if not signature.startswith(b"-----BEGIN PGP SIGNATURE-----"):
            raise ValueError(f"missing armored signature: {relative}")
        observations.append({"path": relative, "sha256": digest, "bytes": len(body), "signaturePresent": True})
    return observations


def await_central(files, read=read_url, clock=time.monotonic, sleep=time.sleep, budget=600):
    """One synchronization budget covers successful reads as well as retryable responses."""
    deadline = clock() + budget

    def remaining():
        seconds = deadline - clock()
        if seconds <= 0:
            raise ValueError("Central artifact synchronization exceeded its deadline")
        return seconds

    def bounded_read(url):
        body = read(url, timeout=min(60, remaining()))
        remaining()
        return body

    while True:
        try:
            return verify_central(files, bounded_read)
        except urllib.error.HTTPError as error:
            error.close()
            if error.code not in {404, 429, 500, 502, 503, 504}:
                raise ValueError(f"Central artifact verification failed (HTTP {error.code})") from None
            sleep(min(10, remaining()))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", default="build/release-publications.json")
    parser.add_argument("--staging", default="build/staging-deploy")
    parser.add_argument("--central", action="store_true")
    parser.add_argument("--output", default="build/central-verification.json")
    args = parser.parse_args()
    files = staged_artifacts(args.manifest, args.staging)
    print(f"Verified {len(files)} staged artifacts across {len(json.loads(Path(args.manifest).read_text()))} publications")
    if not args.central:
        return
    username, password = (os.environ.get(k) for k in ("MAVENCENTRAL_USERNAME", "MAVENCENTRAL_PASSWORD"))
    if not username or not password:
        raise ValueError("Central verification credentials are missing")
    properties = Path("out/jreleaser/output.properties").read_text()
    ids = re.findall(r"^deployMavenCentralSonatypeDeploymentId=(.+)$", properties, re.M)
    if len(ids) != 1:
        raise ValueError("JReleaser must record exactly one deployment ID")
    token = base64.b64encode(f"{username}:{password}".encode()).decode()
    await_published(ids[0], token)
    # Repository synchronization can lag PUBLISHED. One bounded budget covers the entire set.
    observations = await_central(files)
    output = Path(args.output)
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_text(json.dumps({"deploymentId": ids[0], "state": "PUBLISHED", "artifacts": observations}, indent=2) + "\n")
    print(f"Verified all {len(files)} Central artifacts against staging and their signature presence")


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, urllib.error.URLError) as error:
        # Never dump credential-bearing request objects or provider response bodies.
        message = str(error) if isinstance(error, ValueError) else type(error).__name__
        raise SystemExit("Publication verification failed: " + message) from None
