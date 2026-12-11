#!/usr/bin/env python3
"""Build two supplied checkouts, then measure the same #726 harness on their runtimes."""
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import sys
from datetime import datetime, timezone

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
sys.path.insert(0, str(ROOT / "memory-bench" / "harness"))
from home_paths import display

DIST = HERE / "dist"
RAW = HERE / "raw"
BENCH = "com.integrallis.memory.langchain4j.ProviderIndexBench"


def output(*args):
    return subprocess.check_output(args, text=True, stderr=subprocess.STDOUT).strip()


def sha(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def cp(arm):
    return os.pathsep.join([str(DIST / "harness.jar"), *map(str, sorted((DIST / arm).glob("*.jar")))])


def scrub_evidence():
    """Keep measurements verbatim; replace machine-specific account paths with named roots."""
    for path in RAW.iterdir():
        if path.suffix in {".json", ".log", ".txt"}:
            path.write_text(display(path.read_text()))


def build(control):
    if DIST.exists():
        raise SystemExit("dist already exists; use a fresh record checkout")
    DIST.mkdir()
    RAW.mkdir(exist_ok=True)
    manifest = {}
    for arm, root in [("control", control), ("candidate", ROOT)]:
        if output("git", "-C", str(root), "status", "--porcelain"):
            raise SystemExit(f"{arm} checkout must be clean before building")
        manifest[arm] = {"commit": output("git", "-C", str(root), "rev-parse", "HEAD")}
        subprocess.run([str(root / "gradlew"), "-p", str(root), "--no-daemon", "--max-workers=2",
                        "-PreleasedArtifactsOnly=true", "-I", str(HERE / "benchlibs.init.gradle"),
                        f"-Pbench726.out={DIST / arm}", "bench726Libs"], check=True)
        manifest[arm]["jars"] = {p.name: sha(p) for p in sorted((DIST / arm).glob("*.jar"))}
    before, after = manifest["control"]["jars"], manifest["candidate"]["jars"]
    changed = [name for name in before.keys() | after.keys() if before.get(name) != after.get(name)]
    if changed != ["memory-langchain4j-0.0.1-SNAPSHOT.jar"]:
        raise SystemExit(f"unexpected runtime differences: {changed}")
    classes = DIST / "classes"
    classes.mkdir()
    sources = list((HERE / "harness").rglob("*.java"))
    subprocess.run(["javac", "--release", "25", "-proc:full", "-cp", cp("candidate"),
                    "-processorpath", cp("candidate"), "-d", str(classes), *map(str, sources)], check=True)
    subprocess.run(["jar", "--create", "--file", str(DIST / "harness.jar"), "-C", str(classes), "."], check=True)
    manifest["harness_sha256"] = sha(DIST / "harness.jar")
    for arm in ["control", "candidate"]:
        oracle = display(output("java", "--add-modules=jdk.incubator.vector", "-cp", cp(arm), BENCH))
        (RAW / f"oracle-{arm}.txt").write_text(oracle + "\n")
    if (RAW / "oracle-control.txt").read_bytes() != (RAW / "oracle-candidate.txt").read_bytes():
        raise SystemExit("oracle outputs differ")
    manifest["oracle_sha256"] = sha(RAW / "oracle-control.txt")
    (RAW / "artifacts.json").write_text(json.dumps(manifest, indent=2, sort_keys=True) + "\n")
    scrub_evidence()


def measure():
    # Operator checks the captured process list and idle host before invoking this phase.
    host = {"platform": platform.platform(), "java": output("java", "-version"),
            "resource": "local workstation; no rented capacity", "model_weights": "none",
            "start_utc": datetime.now(timezone.utc).isoformat(),
            "active_processes": [line.strip() for line in output("ps", "-Ao", "pid,pcpu,comm").splitlines()[1:]
                                 if float(line.split()[1]) >= 1.0 or line.rstrip().endswith("/java")],
            "disk": output("df", "-h", str(HERE))}
    if sys.platform == "darwin":
        host["hardware"] = output("sysctl", "hw.model", "hw.memsize", "hw.ncpu", "hw.physicalcpu",
                                  "hw.logicalcpu", "machdep.cpu.brand_string", "hw.optional")
    else:
        host["hardware"] = output("lscpu")
    (RAW / "host.json").write_text(json.dumps(host, indent=2) + "\n")
    for order, arm in enumerate(["control", "candidate", "candidate", "control"]):
        stem = f"{order + 1}-{arm}"
        with (RAW / f"{stem}.log").open("w") as log:
            subprocess.run(["java", "--add-modules=jdk.incubator.vector", "-cp", cp(arm),
                            "org.openjdk.jmh.Main", BENCH, "-f", "1", "-t", "1", "-wi", "2",
                            "-i", "3", "-w", "1s", "-r", "1s", "-jvmArgs", "-Xms512m -Xmx512m",
                            "-rf", "json", "-rff", str(RAW / f"{stem}.json")],
                           stdout=log, stderr=subprocess.STDOUT, check=True)
    host["end_utc"] = datetime.now(timezone.utc).isoformat()
    (RAW / "host.json").write_text(json.dumps(host, indent=2) + "\n")
    scrub_evidence()


if __name__ == "__main__":
    if len(sys.argv) == 3 and sys.argv[1] == "build":
        build(Path(sys.argv[2]).resolve())
    elif sys.argv[1:] == ["measure"]:
        measure()
    else:
        raise SystemExit("run.py build CONTROL_CHECKOUT | measure")
