#!/usr/bin/env python3
"""Fetch immutable published artifacts as inert data into an external dataset directory."""
import argparse
from concurrent.futures import ThreadPoolExecutor, as_completed
from datetime import datetime, timezone
import hashlib
import json
from pathlib import Path
import urllib.request

import pyarrow.parquet as pq

PYTHON_REPO = "SWE-bench-submissions/verified_20260217_mini-v2.0.0_deepseek-3-2-high"
PYTHON_PIN = "33b79307e9ea919d81038a079ad7aba6dfa3396a"
JAVA_REPO = "SWE-bench-submissions/multilingual_20260213_mini-v2.0.0a0_deepseek-3-2"
JAVA_PIN = "556e80da7a0d52334a975840edcad924c7d62f58"
JAVA_PROJECTS = {"apache/druid", "apache/lucene", "google/gson", "javaparser/javaparser",
                 "projectlombok/lombok", "reactivex/rxjava"}
INPUTS = {
    "SWE-Bench-CL-Curriculum.json": "91bc39a769b6218419bd44308650e5d2c846ecd3e6f7a6c086f74a37b6db90f7",
    "SWE-bench_Multilingual-846e647b.parquet": "92abca7cb527b41a9f66d03a26ce441ff7319e3a49f985998fd56be4bb9b08b2",
}


def digest(data):
    return hashlib.sha256(data).hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--directory", type=Path, required=True)
    args = parser.parse_args()
    root = args.directory.resolve()
    for name, expected in INPUTS.items():
        if digest((root / name).read_bytes()) != expected:
            raise SystemExit("input digest mismatch: " + name)
    curriculum = json.loads((root / "SWE-Bench-CL-Curriculum.json").read_text())
    python_ids = [task["metadata"]["instance_id"] for sequence in curriculum["sequences"]
                  for task in sequence["tasks"]]
    java_rows = pq.read_table(root / "SWE-bench_Multilingual-846e647b.parquet").to_pylist()
    java_ids = [task["instance_id"] for task in java_rows if task["repo"] in JAVA_PROJECTS]
    if len(python_ids) != 273 or len(set(python_ids)) != len(python_ids):
        raise SystemExit("unexpected curriculum population")
    if len(set(java_ids)) != len(java_ids):
        raise SystemExit("duplicate Java task")
    jobs = []
    for population, repo, pin, ids in (("python", PYTHON_REPO, PYTHON_PIN, python_ids),
                                      ("java", JAVA_REPO, JAVA_PIN, java_ids)):
        for identity in sorted(ids):
            if "/" in identity or ".." in identity:
                raise SystemExit("unsafe instance identity")
            for filename in (identity + ".traj.json", "patch.diff", "report.json"):
                path = identity + "/" + filename
                jobs.append((population, repo, pin, path))

    def fetch(job):
        population, repo, pin, path = job
        url = f"https://raw.githubusercontent.com/{repo}/{pin}/{path}"
        target = root / population / path
        item = {"population": population, "repository": repo, "revision": pin,
                "path": path, "url": url}
        try:
            if not target.exists():
                with urllib.request.urlopen(url, timeout=120) as response:
                    data = response.read(64 * 1024 * 1024 + 1)
                if len(data) > 64 * 1024 * 1024:
                    raise ValueError("artifact exceeds preflight size bound")
                target.parent.mkdir(parents=True, exist_ok=True)
                temporary = target.with_name(target.name + ".part")
                temporary.write_bytes(data)
                temporary.replace(target)
            data = target.read_bytes()
            item.update(status="available", bytes=len(data), sha256=digest(data))
        except Exception as error:
            item.update(status="unavailable", error_type=type(error).__name__)
        return item

    observations = []
    with ThreadPoolExecutor(max_workers=4) as pool:
        for future in as_completed([pool.submit(fetch, job) for job in jobs]):
            observations.append(future.result())
            if len(observations) % 50 == 0:
                print(f"Fetched {len(observations)}/{len(jobs)} artifact observations", flush=True)
    report = {"utc": datetime.now(timezone.utc).isoformat(), "input_sha256": INPUTS,
              "python_tasks": len(python_ids), "java_tasks": len(java_ids),
              "artifacts": sorted(observations, key=lambda item: (item["population"], item["path"]))}
    (root / "artifact-manifest.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    failures = sum(item["status"] != "available" for item in observations)
    print(f"Availability: {len(observations) - failures}/{len(observations)}; no retrieval outcomes computed")
    if failures:
        raise SystemExit(1)


if __name__ == "__main__":
    main()
