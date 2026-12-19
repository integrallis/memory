"""Freeze source and developer-host details before this conformance run (no timing claim)."""
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
from datetime import datetime, timezone
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]


def run(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True).strip()


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


if __name__ == "__main__":
    names = ["gradle.properties", "build.gradle.kts", "memory-bench/build.gradle.kts",
             "memory-bench/src/main/java/com/integrallis/memory/bench/PoisoningSweep.java",
             "memory-bench/src/main/java/com/integrallis/memory/bench/ProjectionPoisoning.java",
             "memory-bench/src/main/java/com/integrallis/memory/bench/ParallelEmbedder.java",
             "memory-bench/src/test/java/com/integrallis/memory/bench/ProjectionPoisoningTest.java",
             "memory-core/src/main/java/com/integrallis/memory/core/projection/Projection.java",
             "memory-core/src/main/java/com/integrallis/memory/core/projection/ProjectionWriteBack.java",
             "memory-core/src/main/java/com/integrallis/memory/core/MemoryStore.java",
             "memory-facade/src/main/java/com/integrallis/memory/facade/Memory.java",
             "memory-api/src/main/java/com/integrallis/memory/api/model/MemoryRecord.java"]
    names += [str(p.relative_to(ROOT)) for p in HERE.iterdir()
              if p.suffix in (".py", ".sh", ".gradle") or p.name == "PROTOCOL.md"]
    reports = sorted((ROOT / "memory-bench/build/test-results/test").glob("TEST-*.xml"))
    totals = {key: sum(int(ET.parse(p).getroot().get(key, 0)) for p in reports)
              for key in ("tests", "failures", "errors", "skipped")}
    if totals["tests"] < 200 or totals["failures"] or totals["errors"]:
        raise SystemExit("Complete passing benchmark-module correctness reports required")
    free = shutil.disk_usage(ROOT).free
    if free < 4 * 1024**3:
        raise SystemExit("Need twice the planned sub-2-GiB workspace free")
    processes = run("ps", "-Ao", "pid,pcpu,comm")
    selected = [line for line in processes.splitlines() if any(name in line.lower()
                for name in ("java", "gradle", "python", "llama", "ollama"))]
    data = {
        "capturedUtc": datetime.now(timezone.utc).isoformat(),
        "baseCommit": run("git", "rev-parse", "HEAD"),
        "runCommit": "recorded after source freeze in raw/run.commit",
        "resource": "existing local Intel Mac; zero provider/hosted-model spend",
        "scope": "conformance counts only; busy desktop is not used for latency or throughput qualification",
        "os": run("sw_vers"), "kernel": run("uname", "-a"),
        "hardware": run("sysctl", "machdep.cpu.brand_string", "hw.physicalcpu", "hw.logicalcpu",
                        "hw.memsize", "machdep.cpu.features", "machdep.cpu.leaf7_features"),
        "java": subprocess.run(["java", "-version"], capture_output=True, text=True, check=True).stderr.strip(),
        "model": "model.json and marker.json pin the descriptor, marker and cached GGUF",
        "runtime": "raw/runtime.json records all resolved runtime jars; raw/result.json records the child JVM",
        "embeddingWorkers": 2, "maximumHeap": "8 GiB", "freeBytes": free,
        "experimentProcesses": selected,
        "sourceFilesSha256": {name: digest(ROOT / name) for name in sorted(names)},
        "oracle": {"command": ":memory-bench:check :verifyReachability :verifyE2eCoverage -PreleasedArtifactsOnly=true",
                   "totals": totals, "reportsSha256": {p.name: digest(p) for p in reports}},
    }
    text = json.dumps(data, indent=2).replace(str(Path.home()), "${user.home}") + "\n"
    (HERE / "environment.json").write_text(text)
    oracle = HERE / "oracle"
    oracle.mkdir(exist_ok=True)
    report = ROOT / "memory-bench/build/test-results/test/TEST-com.integrallis.memory.bench.ProjectionPoisoningTest.xml"
    (oracle / report.name).write_text(report.read_text().replace(str(Path.home()), "${user.home}"))
    print(json.dumps({"sourceFiles": len(names), "oracle": totals, "freeGiB": round(free / 1024**3, 1),
                      "experimentProcesses": selected}))
