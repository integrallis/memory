#!/usr/bin/env python3
"""Re-derive component timings and the predeclared #726 gates from retained JMH JSON."""
import json
from pathlib import Path
from statistics import mean

HERE = Path(__file__).resolve().parent
rows = {}
for arm in ("control", "candidate"):
    paths = sorted((HERE / "raw").glob(f"[1-4]-{arm}.json"))
    assert len(paths) == 2, (arm, "expected two forks")
    for path in paths:
        results = json.loads(path.read_text())
        assert {int(r["params"]["count"]) for r in results} == {128, 512, 2048}
        for result in results:
            assert result["primaryMetric"]["scoreUnit"] == "us/op"
            values = result["primaryMetric"]["rawData"]
            assert len(values) == 1 and len(values[0]) == 3
            rows.setdefault((arm, int(result["params"]["count"])), []).append(mean(values[0]))

lines = ["# Measured results", "", "Mean microseconds for one pass over all providers; two fresh JVM forks per arm.",
         "Fork means are retained below; initialization and JIT warmup are excluded.", "",
         "| Providers | Control, us/pass | Candidate, us/pass | Speedup |",
         "|---:|---:|---:|---:|"]
for size in (128, 512, 2048):
    control, candidate = (mean(rows[(arm, size)]) for arm in ("control", "candidate"))
    lines.append(f"| {size:,} | {control:.3f} | {candidate:.3f} | {control / candidate:.2f}x |")
ratio = mean(rows[("candidate", 2048)]) / mean(rows[("control", 2048)])
growth = mean(rows[("candidate", 2048)]) / mean(rows[("candidate", 512)])
passed = ratio <= 0.5 and growth <= 6
lines += ["", f"Candidate/control at 2,048: {ratio:.6f} (limit 0.5).",
          f"Candidate growth, 512 to 2,048: {growth:.3f}x (limit 6x).",
          f"Timing gate: {'PASS' if passed else 'FAIL'}.", "",
          "| Arm | Providers | Fork means, us/pass |", "|---|---:|---|"]
for (arm, size), values in sorted(rows.items()):
    lines.append(f"| {arm} | {size:,} | {', '.join(f'{v:.3f}' for v in values)} |")
(HERE / "results.md").write_text("\n".join(lines) + "\n")
