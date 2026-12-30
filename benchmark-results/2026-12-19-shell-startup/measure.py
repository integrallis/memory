"""Run the preregistered dev-box experiment once. Requires a clean, qualified checkout."""
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
from datetime import datetime, timezone

RECORD = Path(__file__).resolve().parent
REPO = RECORD.parents[1]
JVM_ARGS = ["-Xms256m", "-Xmx512m", "--enable-native-access=ALL-UNNAMED",
            "--add-modules=jdk.incubator.vector"]


def run(*args):
    return subprocess.check_output(args, cwd=REPO, text=True).strip()


def digest(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def now():
    return datetime.now(timezone.utc).isoformat()


if __name__ == "__main__":
    if run("git", "status", "--porcelain"):
        raise SystemExit("Commit source, instrumentation and protocol before timing")
    if (RECORD / "observations.jsonl").exists():
        raise SystemExit("Refusing to overwrite a measurement")
    java_home = Path(os.environ["JAVA_HOME"])
    lib = REPO / "memory-cli/build/install/memory/lib"
    jars = sorted(lib.glob("*.jar"))
    if not jars:
        raise SystemExit("Build the qualified installDist first")
    workspace = Path(tempfile.mkdtemp(prefix="memory-shell-startup-"))
    classes = workspace / "classes"
    classes.mkdir()
    subprocess.run([str(java_home / "bin/javac"), "-Werror", "-Xlint:all", "-cp", str(lib / "*"),
                    "-d", str(classes), str(RECORD / "ShellStartupProbe.java")], check=True)
    free = shutil.disk_usage(workspace).free
    if free < 2 * 1024**3:
        raise SystemExit("Need at least 2 GiB free for the sub-1-GiB experiment")
    reports = sorted((REPO / "memory-cli/build/test-results/test").glob("TEST-*.xml"))
    import xml.etree.ElementTree as ET
    totals = dict(tests=0, failures=0, errors=0, skipped=0)
    for report in reports:
        suite = ET.parse(report).getroot()
        for key in totals:
            totals[key] += int(suite.attrib.get(key, "0"))
    if totals["tests"] < 100 or totals["failures"] or totals["errors"]:
        raise SystemExit("Complete passing CLI correctness reports required")
    processes = run("ps", "-Ao", "pid,pcpu,comm")
    busy = []
    for line in processes.splitlines()[1:]:
        fields = line.split(None, 2)
        if (len(fields) == 3 and float(fields[1]) >= 20 and int(fields[0]) != os.getpid()
                and Path(fields[2]).name.lower().startswith(("java", "python"))):
            busy.append(line)
    if busy:
        raise SystemExit("Host busy; defer timing:\n" + "\n".join(busy))
    metadata = {
        "startedUtc": now(), "source": run("git", "rev-parse", "HEAD"),
        "resource": "local Intel Mac development host; no provisioned resource or hosted inference",
        "workspace": str(workspace), "freeBytes": free, "preflightProcesses": processes,
        "environmentPolicy": "shared dev desktop; CPU-active Java/Python workloads deferred; GUI and OS activity retained",
        "preflightLoad": run("sysctl", "vm.loadavg"), "forkEnvironment": [],
        "os": run("sw_vers"), "kernel": run("uname", "-a"),
        "hardware": run("sysctl", "machdep.cpu.brand_string", "hw.physicalcpu", "hw.logicalcpu",
                        "hw.memsize", "machdep.cpu.features", "machdep.cpu.leaf7_features"),
        "java": subprocess.run([str(java_home / "bin/java"), "-version"], capture_output=True,
                               text=True, check=True).stderr.strip(),
        "javaHome": str(java_home), "jvmArgs": JVM_ARGS,
        "runtimeSha256": {p.name: digest(p) for p in jars},
        "oracle": {"command": ":memory-cli:check :verifyReachability :verifyE2eCoverage -PreleasedArtifactsOnly=true",
                   "junitTotals": totals, "reportSha256": {p.name: digest(p) for p in reports}},
        "model": "none; model factories throw if opened",
        "protocolSha256": digest(RECORD / "PROTOCOL.md"),
        "probeSha256": digest(RECORD / "ShellStartupProbe.java"),
    }
    (RECORD / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    oracle = RECORD / "oracle"
    oracle.mkdir()
    for name in ("ShellCommandTest", "ShellMemoryIdsTest", "SchemaDriftTest"):
        path = REPO / f"memory-cli/build/test-results/test/TEST-com.integrallis.memory.cli.{name}.xml"
        shutil.copy2(path, oracle / path.name)
    with (RECORD / "observations.jsonl").open("w") as output, (RECORD / "stderr.txt").open("w") as err:
        for fork in range(1, 4):
            environment = {"fork": fork, "startedUtc": now(),
                           "beforeProcesses": run("ps", "-Ao", "pid,pcpu,comm"),
                           "beforeLoad": run("sysctl", "vm.loadavg")}
            metadata["forkEnvironment"].append(environment)
            (RECORD / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
            subprocess.run([str(java_home / "bin/java"), *JVM_ARGS, "-cp", str(classes) + os.pathsep + str(lib / "*"),
                            "com.integrallis.memory.cli.ShellStartupProbe", str(workspace / f"fork-{fork}"),
                            str(fork), metadata["source"]], stdout=output, stderr=err, check=True)
            environment.update(finishedUtc=now(),
                               afterProcesses=run("ps", "-Ao", "pid,pcpu,comm"),
                               afterLoad=run("sysctl", "vm.loadavg"))
            (RECORD / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    metadata["finishedUtc"] = now()
    (RECORD / "metadata.json").write_text(json.dumps(metadata, indent=2) + "\n")
    subprocess.run(["python3", str(RECORD / "summarize.py")], check=True)
