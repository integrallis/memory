#!/usr/bin/env python3
"""Run the frozen C12 experiment once; preserve failure output and runtime provenance."""
import hashlib
import json
import os
from pathlib import Path
import platform
import subprocess
import time
from datetime import datetime, timezone

RECORD = Path(__file__).resolve().parent
ROOT = RECORD.parent.parent
PINS = {
    "longmemeval-s.json": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
    "locomo10.json": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4",
}


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def utc():
    return datetime.now(timezone.utc).isoformat()


def write_json(path, data):
    path.write_text(json.dumps(data, indent=2, sort_keys=True) + "\n")


def run():
    os.chdir(ROOT)
    if subprocess.check_output(["git", "status", "--porcelain", "--untracked-files=no"], text=True).strip():
        raise SystemExit("refusing modified tracked files")
    unknown = subprocess.check_output(["git", "ls-files", "--others", "--exclude-standard"], text=True).splitlines()
    if any("/src/" in p or (p.startswith(str(RECORD.relative_to(ROOT))) and "/raw/" not in p)
           for p in unknown if "__pycache__" not in p):
        raise SystemExit("refusing untracked experiment or source files")
    datasets = Path(os.environ.get("MEMORY_DATASETS", ROOT.parent / "memory-datasets")) / "cache"
    for name, expected in PINS.items():
        if digest(datasets / name) != expected:
            raise SystemExit("dataset hash mismatch: " + name)
    raw = RECORD / "raw"
    raw.mkdir(exist_ok=False)
    metadata = {
        "startedUtc": utc(), "sourceCommit": subprocess.check_output(["git", "rev-parse", "HEAD"], text=True).strip(),
        "protocolSha256": digest(RECORD / "PROTOCOL.md"), "datasets": PINS,
        "platform": platform.platform(), "cpuCount": os.cpu_count(), "budgetSeconds": 7200,
        "timingClaim": False, "status": "preparing",
    }
    write_json(raw / "metadata.json", metadata)
    java = str(Path(os.environ["JAVA_HOME"]) / "bin" / "java")
    java_version = subprocess.run([java, "-XshowSettings:vm", "-version"], text=True, capture_output=True, check=True)
    (raw / "jvm.txt").write_text(java_version.stdout + java_version.stderr)
    if platform.system() == "Darwin":
        (raw / "hardware.txt").write_text(subprocess.check_output(
            ["sysctl", "hw.model", "hw.memsize", "hw.physicalcpu", "hw.logicalcpu", "machdep.cpu.brand_string"], text=True))
    built = subprocess.run(["./gradlew", "-q", ":memory-bench:installDist", ":memory-bench:printProbeClasspath",
                            "-PreleasedArtifactsOnly=true", "--max-workers=2", "--console=plain"], text=True, capture_output=True)
    (raw / "build.log").write_text((built.stdout + built.stderr).replace(str(Path.home()), "${HOME}").rstrip() + "\n")
    if built.returncode:
        metadata.update(status="build-failed", finishedUtc=utc(), exitCode=built.returncode)
        write_json(raw / "metadata.json", metadata)
        raise SystemExit(built.returncode)
    candidates = [line for line in built.stdout.splitlines() if "/memory-bench/build/classes/java/main" in line]
    if len(candidates) != 1:
        raise SystemExit("cannot identify one complete runtime classpath")
    classpath = candidates[0]
    artifacts = []
    for index, entry in enumerate(classpath.split(os.pathsep)):
        path = Path(entry)
        if path.is_file():
            artifacts.append({"order": index, "name": path.name, "sha256": digest(path), "bytes": path.stat().st_size})
        elif path.is_dir():
            files = [{"path": str(p.relative_to(path)), "sha256": digest(p)}
                     for p in sorted(path.rglob("*")) if p.is_file()]
            artifacts.append({"order": index, "directory": str(path.relative_to(ROOT)), "files": files})
        elif str(path).endswith("/build/resources/main"):
            artifacts.append({"order": index, "absentResources": str(path.relative_to(ROOT))})
        else:
            raise SystemExit("missing runtime artifact: " + entry)
    write_json(raw / "runtime.json", artifacts)
    metadata.update(status="running", runtimeSha256=digest(raw / "runtime.json"), executionStartedUtc=utc())
    write_json(raw / "metadata.json", metadata)
    command = [java, "-Xmx4g", "--add-modules", "jdk.incubator.vector", "--enable-native-access=ALL-UNNAMED",
               "-Dleak.datasets=longmemeval-s-paired,locomo10", "-Dleak.tiers=server",
               "-Dleak.seed=267", "-Dleak.budgetSeconds=7200", "-cp", classpath,
               "com.integrallis.memory.bench.DerivedLeakSweep", str(raw / "result.json"),
               str(datasets / "longmemeval-s.json"), str(datasets / "locomo10.json"),
               "session-facts:off,session-facts:retire-exclusive", str(RECORD.relative_to(ROOT) / "PROTOCOL.md")]
    started = time.monotonic()
    with (raw / "run.log").open("x") as log:
        try:
            result = subprocess.run(command, stdout=log, stderr=subprocess.STDOUT, timeout=7200)
            metadata.update(exitCode=result.returncode, status="complete" if result.returncode == 0 else "failed")
        except subprocess.TimeoutExpired:
            metadata.update(exitCode=124, status="stopped-budget")
    metadata.update(finishedUtc=utc(), wallSeconds=time.monotonic() - started,
                    logSha256=digest(raw / "run.log"))
    if (raw / "result.json").exists():
        metadata["resultSha256"] = digest(raw / "result.json")
    write_json(raw / "metadata.json", metadata)
    print(json.dumps({k: metadata[k] for k in ("status", "exitCode", "wallSeconds")}), flush=True)
    raise SystemExit(metadata["exitCode"])


if __name__ == "__main__":
    run()
