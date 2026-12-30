#!/usr/bin/env python3
"""Pin a clean instrument source and inputs before running. No model execution.

Usage: prepare.py NEW_METADATA_DIRECTORY DATASET MODEL_GGUF
Run from a clean checkout of the recorded source commit, not an arbitrary later main.
"""
import hashlib
import json
from pathlib import Path
import platform
import shutil
import subprocess
import sys

from capture import MODEL_SHA, ORACLE_SHA

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
DATA_SHA = "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442"


def command(*args):
    return subprocess.check_output(args, cwd=ROOT, text=True).strip()


def sha(path):
    return hashlib.file_digest(Path(path).open("rb"), "sha256").hexdigest()


def main():
    destination, dataset, model = map(Path, sys.argv[1:])
    if destination.exists():
        raise ValueError("metadata destination already exists")
    if command("git", "status", "--porcelain"):
        raise ValueError("measurement requires clean source")
    oracle = Path(shutil.which("llama-tokenize"))
    if sha(dataset) != DATA_SHA or sha(model) != MODEL_SHA or sha(oracle) != ORACLE_SHA:
        raise ValueError("dataset, model or oracle differs from protocol")
    sources = ["memory-bench/src/main/java/com/integrallis/memory/bench/CappedIndexBudget.java",
               "memory-bench/src/main/java/com/integrallis/memory/bench/ProjectionRenderSweep.java",
               "memory-core/src/main/java/com/integrallis/memory/core/projection/Projection.java",
               "memory-core/src/main/java/com/integrallis/memory/core/projection/ProjectionPolicy.java",
               "memory-bench/build.gradle.kts", "gradle.properties",
               "memory-inference/src/main/java/com/integrallis/memory/inference/ModelTokenizer.java"]
    sources += [str(p.relative_to(ROOT)) for p in sorted(HERE.iterdir()) if p.suffix in (".py", ".gradle")]
    env = dict(protocolCommit=command("git", "rev-parse", "HEAD"), sourceCommit=command("git", "rev-parse", "HEAD"),
               sourceFilesSha256={name: sha(ROOT / name) for name in sources},
               dataset=dict(name="LongMemEval-S cleaned", sha256=DATA_SHA,
                            selection="ProjectionRenderSweep.turns; first 10000 distinct turns"),
               modelSha256=MODEL_SHA, modelMarkerSha256="cd5dd5373031ec8a9f4582ae63e717d982cae1999c8276cf03633b514d9b02dd",
               modelMarkerBytes=13496, oracle=dict(name="llama.cpp llama-tokenize", version="9960",
                   revision="a935fbffe1a3d31509c325c116454ab5d56b2eb8", binarySha256=ORACLE_SHA),
               machine=dict(resource="existing developer Mac; no provisioned resource",
                            os=platform.system(), kernel=platform.release(), architecture=platform.machine()),
               constraints=dict(heapBytes=4 * 1024**3, generationCalls=0, providerSpend=0,
                                timingClaim=False, concurrentLocalTestsOrBenchmarks="other qualification runs active; no timing claims"))
    if platform.system() == "Darwin":
        env["machine"].update(cpu=command("sysctl", "-n", "machdep.cpu.brand_string"),
                              memoryBytes=int(command("sysctl", "-n", "hw.memsize")),
                              physicalCores=int(command("sysctl", "-n", "hw.physicalcpu")),
                              logicalCpus=int(command("sysctl", "-n", "hw.logicalcpu")))
    destination.mkdir(parents=True)
    (destination / "environment.json").write_text(json.dumps(env, indent=2) + "\n")
    print("Verified clean source, dataset, GGUF and independent oracle hashes")


if __name__ == "__main__":
    main()
