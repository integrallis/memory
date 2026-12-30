#!/usr/bin/env python3
"""Run the frozen instrumentation cells with local Memory/ModelJars processes only."""
import argparse
import hashlib
import json
import os
import re
from pathlib import Path
import secrets
import socket
import subprocess
import sys
import time
from datetime import datetime, timezone
from urllib.request import Request, urlopen

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
MODEL = "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1"


def sha(path):
    h = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def write(path, value):
    path.write_text(json.dumps(value, indent=2, sort_keys=True) + "\n")


def weight_hashes(log):
    paths = set(re.findall(r"(/[^\s]+/cache/sha256/[0-9a-f]{2}/[0-9a-f]{64}/[^\s]+)", log.read_text()))
    out = {}
    for name in sorted(paths):
        path = Path(name)
        if path.is_file():
            expected = path.parent.name
            actual = sha(path)
            if actual != expected:
                raise RuntimeError("model cache content hash mismatch")
            out[path.name + ":" + expected] = actual
    if not out:
        raise RuntimeError("model weight path was not recorded in startup log")
    return out


def now():
    return datetime.now(timezone.utc).isoformat()


def port():
    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        return sock.getsockname()[1]


def wait_json(url, process, deadline, token=None):
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError("local process exited before readiness")
        try:
            request = Request(url, headers={"Authorization": "Bearer " + token} if token else {})
            with urlopen(request, timeout=2) as response:
                return json.load(response)
        except (OSError, ValueError):
            time.sleep(.5)
    raise TimeoutError("local process did not become ready within the cell budget")


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=30)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--datasets", type=Path, required=True)
    parser.add_argument("--classpath-file", type=Path, required=True)
    parser.add_argument("--java-home", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    if subprocess.check_output(["git", "status", "--porcelain"], cwd=ROOT).strip():
        raise SystemExit("refusing a dirty measured source tree")
    args.output.mkdir(parents=True, exist_ok=False)
    commit = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
    cp = args.classpath_file.read_text().strip()
    java = str(args.java_home / "bin/java")
    jars = sorted((ROOT / "memory-server/build/libs").glob("*-SNAPSHOT.jar"))
    if len(jars) != 1:
        raise RuntimeError("expected one server bootJar")
    inputs = {name: args.datasets / name for name in ("longmemeval-s.json", "locomo10.json")}
    locomo = json.loads(inputs["locomo10.json"].read_text())
    conversation = str(locomo[0]["sample_id"])
    runtime = []
    for entry in cp.split(os.pathsep):
        path = Path(entry)
        if path.is_file():
            runtime.append({"name": path.name, "sha256": sha(path)})
        elif path.is_dir():
            runtime.extend({"name": str(p.relative_to(ROOT)), "sha256": sha(p)}
                           for p in sorted(path.rglob("*.class")))
    write(args.output / "runtime.json", runtime)
    write(args.output / "metadata.json", {
        "started_utc": now(), "commit": commit, "protocol_sha256": sha(HERE / "PROTOCOL.md"),
        "amendment_sha256": {p.name: sha(p) for p in sorted(HERE.glob("AMENDMENT*.md"))},
        "server_jar_sha256": sha(jars[0]), "runtime_sha256": sha(args.output / "runtime.json"),
        "reader": MODEL, "input_sha256": {k: sha(v) for k, v in inputs.items()},
        "hardware": subprocess.check_output(["sysctl", "-n", "machdep.cpu.brand_string", "hw.physicalcpu", "hw.logicalcpu", "hw.memsize"], text=True),
        "python": sys.version, "platform": subprocess.check_output(["uname", "-a"], text=True).strip(),
        "jvm": subprocess.run([java, "-version"], capture_output=True, text=True, check=True).stderr,
        "measurement": "instrumentation smoke; busy local host; no quality or performance qualification"})
    env = dict(os.environ)
    # Explicit local models and loopback token; no inherited hosted configuration is needed.
    for key in list(env):
        if key.startswith("MEMORY_") or key in ("OPENAI_API_KEY", "ANTHROPIC_API_KEY"):
            env.pop(key)
    env.update({"MEMORY_BENCH_LOCAL_MODEL": "local:" + MODEL})
    jvm = [java, "-Xmx4g", "--add-modules=jdk.incubator.vector",
           "--enable-native-access=ALL-UNNAMED", "-Dvectors.gguf.threads=2"]
    reader_port = port()
    base_reader = f"http://127.0.0.1:{reader_port}/v1"
    env["MEMORY_BENCH_LOCAL_BASE_URL"] = base_reader
    with (args.output / "reader.log").open("w") as reader_log:
        reader = subprocess.Popen(jvm + ["-Dmodels.purejava.maxContextLength=8192", "-cp", cp,
            "com.integrallis.memory.bench.reader.LocalReader", "--model", MODEL,
            "--port", str(reader_port)], cwd=ROOT, env=env, stdout=reader_log, stderr=subprocess.STDOUT)
        try:
            descriptor = wait_json(base_reader + "/models", reader, time.monotonic() + 600)
            write(args.output / "reader-models.json", descriptor)
            write(args.output / "reader-weights.json", weight_hashes(args.output / "reader.log"))
            for dataset in ("longmemeval", "locomo", "memoryagentbench"):
                for replicate in range(1, 4):
                    cell = args.output / f"{dataset}-r{replicate}"
                    cell.mkdir()
                    started, deadline = now(), time.monotonic() + 3600
                    server_port, token = port(), secrets.token_urlsafe(32)
                    base = f"http://127.0.0.1:{server_port}"
                    cell_env = dict(env, MEMORY_TOKEN=token, MEMORY_AUTH="token",
                        MEMORY_DATA_DIR=str((cell / "store").resolve()), MEMORY_EMBEDDER="minilm",
                        MEMORY_EMBEDDER_WORKERS="1", MEMORY_FACTS="false", MEMORY_RERANK="false",
                        MEMORY_SUMMARIZER="false", MEMORY_SERVER_URL=base)
                    common = ["--base-url", base, "--model", "local:" + MODEL, "--retrieve-num", "2",
                              "--max-questions", "3", "--store-workers", "1", "--output-dir", str(cell / "results")]
                    if dataset == "longmemeval":
                        runner = "run_longmemeval.py"
                        options = ["--dataset", str(inputs["longmemeval-s.json"]), "--reading", "direct",
                                   "--run-tag", f"cost-lme-r{replicate}", "--judge-model", "local:" + MODEL]
                    elif dataset == "locomo":
                        runner = "run_locomo.py"
                        options = ["--dataset", str(inputs["locomo10.json"]), "--conversations", conversation,
                                   "--run-tag", f"cost-locomo-r{replicate}", "--judge-model", "local:" + MODEL]
                    else:
                        runner = "run_memory_bench.py"
                        options = ["--competency", "Accurate_Retrieval", "--max-samples", "1",
                                   "--max-answer-tokens", "32"]
                    with (cell / "server.log").open("w") as server_log:
                        server = subprocess.Popen(jvm + ["-jar", str(jars[0]), "--server.address=127.0.0.1",
                            f"--server.port={server_port}"], cwd=ROOT, env=cell_env,
                            stdout=server_log, stderr=subprocess.STDOUT)
                        try:
                            config = wait_json(base + "/api/v1/config", server, deadline, token)
                            write(cell / "config-before.json", config)
                            write(cell / "server-weights.json", weight_hashes(cell / "server.log"))
                            command = [sys.executable, str(ROOT / "memory-bench/harness" / runner)] + common + options
                            write(cell / "invocation.json", {"runner": runner, "options": common + options,
                                                             "started_utc": started})
                            with (cell / "runner.log").open("w") as log:
                                result = subprocess.run(command, cwd=ROOT, env=cell_env, stdout=log,
                                    stderr=subprocess.STDOUT, timeout=max(1, deadline - time.monotonic()))
                            if result.returncode:
                                raise RuntimeError(f"runner exited {result.returncode}")
                            # No successful exit can disguise missing or failed observations.
                            from summarize import validate_result
                            finals = list((cell / "results").glob("results_*.json"))
                            if len(finals) != 1:
                                raise RuntimeError("expected one completed result")
                            metrics = validate_result(json.loads(finals[0].read_text()))
                            write(cell / "status.json", {"status": "pass", "started_utc": started,
                                "finished_utc": now(), "result_sha256": sha(finals[0]), "metrics": metrics})
                            print(cell.name + " passed", flush=True)
                        except BaseException as error:
                            write(cell / "status.json", {"status": "fail", "started_utc": started,
                                "finished_utc": now(), "error_type": type(error).__name__})
                            raise
                        finally:
                            stop(server)
        finally:
            stop(reader)


if __name__ == "__main__":
    main()
