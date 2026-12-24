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
SUFFIXES = (".pom", ".jar", "-sources.jar", "-javadoc.jar")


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
    actual = {p.parent.relative_to(staging) for p in Path(staging).rglob("*.pom")}
    if actual != expected:
        raise ValueError("staging contains missing, extra or stale publication versions")
    return files


def read_url(url, token=None):
    headers = {"User-Agent": "integrallis-memory-release"}
    if token:
        headers["Authorization"] = "Bearer " + token
    request = urllib.request.Request(url, headers=headers, method="POST" if token else "GET")
    with urllib.request.urlopen(request, timeout=60) as response:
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


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--manifest", default="build/release-publications.json")
    parser.add_argument("--staging", default="build/staging-deploy")
    parser.add_argument("--central", action="store_true")
    parser.add_argument("--output", default="build/central-verification.json")
    args = parser.parse_args()
    files = staged_artifacts(args.manifest, args.staging)
    print(f"Verified {len(files)} staged artifacts across {len(files) // len(SUFFIXES)} publications")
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
    deadline = time.monotonic() + 600
    while True:
        try:
            observations = verify_central(files)
            break
        except urllib.error.HTTPError as error:
            if error.code not in {404, 429, 500, 502, 503, 504} or time.monotonic() >= deadline:
                raise ValueError(f"Central artifact verification failed (HTTP {error.code})") from None
            time.sleep(10)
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
