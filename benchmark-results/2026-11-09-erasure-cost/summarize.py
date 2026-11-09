#!/usr/bin/env python3
"""#325 erasure cost: derives every reported number from raw run.json + ops.csv artifacts.

    python3 summarize.py <results-dir> <tier> <cell> [<cell> ...]

Writes <results-dir>/summary-<tier>.json and .md. Definitions are in README.md ("Metrics"); this
file is their only implementation. Percentiles are nearest-rank. Nothing here is hand-typed into a
table: every number in the .md comes from the .json written beside it.

The decision rule is evaluated only when thresholds.json in this directory has "confirmed": true,
so a proposed threshold cannot be applied to data as if the owner had agreed to it.
"""
import csv
import json
import math
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ARMS = tuple(os.environ.get("ARMS", "baseline candidate").split())
KEYS_PROTOCOL = HERE.parent / "2026-11-09-per-segment-keys-overhead"
WRITERS = ("memory_write", "session_write")
PROBES = ("probe_memory_write", "probe_session_write", "probe_recall")
WARMUP_NS = 2_000_000_000  # the first 2 s of load are excluded from the quiet windows


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p * len(ordered)) - 1)]


def ms(ns):
    return None if ns is None else round(ns / 1e6, 3)


def load(run_dir):
    run = json.loads((run_dir / "run.json").read_text())
    ops = []
    with (run_dir / "ops.csv").open() as f:
        for row in csv.DictReader(f):
            ops.append(
                (
                    row["kind"],
                    int(row["due_ns"]),
                    int(row["start_ns"]),
                    int(row["end_ns"]),
                    row["ok"] == "1",
                    int(row["tag"]),
                )
            )
    return run, ops


def summarize_arm(run, ops):
    events = run["erasure_events"]
    windows = [(e["t0_ns"], e["t1_ns"]) for e in events]
    erasure_ns = [t1 - t0 for t0, t1 in windows]
    hz = {
        "memory_write": run["config"]["writer_hz"],
        "session_write": run["config"]["session_hz"],
        "recall": run["config"]["reader_hz"],
    }

    def overlaps(op, window):
        start, end = op[2], op[3]
        return start <= window[1] and end >= window[0]

    def in_any_window(op):
        return any(overlaps(op, w) for w in windows)

    first_due = min((op[1] for op in ops), default=0)
    last_window_end = max((w[1] for w in windows), default=0)

    out = {
        "erasures": len(events),
        "erasures_failed": sum(1 for e in events if not e.get("ok")),
        "erasure_ms": {"p50": ms(pct(erasure_ns, 0.50)), "p95": ms(pct(erasure_ns, 0.95)), "max": ms(max(erasure_ns))},
        "records_erased_per_erasure": sorted({e.get("records_erased") for e in events}),
        "gc_ms_during_erasures": sum(e["gc_ms"] for e in events),
        "ops_failed": run["ops_failed"],
        "stall_ms": {},
        "quiet_ms": {},
        "saturated": [],
    }
    # Probes: one of each kind issued probe_delay_ms after each erasure starts (tag = the erasure's
    # index), and quiet rounds outside every erasure (tag = -1). A probe's latency is the stall.
    out["probe_ms"] = {}
    for kind in PROBES:
        during = [op[3] - op[2] for op in ops if op[0] == kind and op[5] >= 0]
        quiet = [op[3] - op[2] for op in ops if op[0] == kind and op[5] < 0]
        out["probe_ms"][kind] = {
            "during": {"n": len(during), "p50": ms(pct(during, 0.50)), "p95": ms(pct(during, 0.95)), "max": ms(max(during) if during else None)},
            "quiet": {"n": len(quiet), "p50": ms(pct(quiet, 0.50)), "p95": ms(pct(quiet, 0.95))},
        }
    for kind in WRITERS + ("recall",):
        kind_ops = [op for op in ops if op[0] == kind]
        if not kind_ops:
            out["stall_ms"][kind] = None
            out["quiet_ms"][kind] = None
            continue
        per_erasure = []
        with_ops = 0
        for w in windows:
            lat = [op[3] - op[2] for op in kind_ops if overlaps(op, w)]
            if lat:
                with_ops += 1
            per_erasure.append(max(lat) if lat else 0)
        quiet = [
            op[3] - op[2]
            for op in kind_ops
            if op[2] >= first_due + WARMUP_NS and not in_any_window(op)
        ]
        during = [op[3] - op[2] for op in kind_ops if in_any_window(op)]
        # The excess is the part of the stall the erasure added: the longest overlapping operation
        # less the same thread's quiet p95. Raw is what a writer sees; excess is what it owes the
        # erasure. Both are reported; the decision rule reads the raw stall.
        quiet_p95 = pct(
            [op[3] - op[2] for op in kind_ops if op[2] >= first_due + WARMUP_NS and not in_any_window(op)],
            0.95,
        ) or 0
        excess = [max(0, v - quiet_p95) for v in per_erasure]
        out["stall_ms"][kind] = {
            "p50": ms(pct(per_erasure, 0.50)),
            "p95": ms(pct(per_erasure, 0.95)),
            "max": ms(max(per_erasure) if per_erasure else None),
            "excess_over_quiet_p95": {"p50": ms(pct(excess, 0.50)), "p95": ms(pct(excess, 0.95))},
            "erasures_with_an_overlapping_op": with_ops,
            "samples": len(per_erasure),
        }
        out["quiet_ms"][kind] = {"n": len(quiet), "p50": ms(pct(quiet, 0.50)), "p95": ms(pct(quiet, 0.95))}
        if kind == "recall":
            out["background_recall_during_erasure_ms"] = {
                "n": len(during),
                "p50": ms(pct(during, 0.50)),
                "p95": ms(pct(during, 0.95)),
            }
        # The pacing is only the configured rate if the quiet system keeps up with it; a thread
        # that cannot is reported as saturated, and its stall numbers include its own slowness.
        q95 = pct(quiet, 0.95)
        out["quiet_ms"][kind]["achieved_hz"] = (
            round(len(kind_ops) / ((max(op[3] for op in kind_ops) - min(op[2] for op in kind_ops)) / 1e9), 3)
            if kind_ops else None
        )
        if q95 is not None and hz[kind] > 0 and q95 > 1e9 / hz[kind]:
            out["saturated"].append(kind)
    before, after = run["disk_before"], run["disk_after"]
    out["disk_bytes"] = {
        key: {"before": before[key], "after": after[key]}
        for key in ("memories_log", "sessions_log", "vectors", "total", "vector_generations")
    }
    out["residue_occurrences"] = run["residue"]["occurrences"]
    out["kept_plaintext_occurrences"] = run["kept_plaintext"]["occurrences"]
    out["encrypting_document_store"] = run["arm"].get("encrypting_document_store", False)
    out["residue_files"] = run["residue"]["files"]
    out["open_ms"] = run["open_ms"]
    out["open_reembedded"] = run["open_reembedded"]
    out["aborted"] = run.get("aborted")
    out["erasures_planned"] = run["config"]["erasures"]
    out["arm_identity"] = run["arm"]["kind"]
    out["load_after_last_erasure_ms"] = ms(max((op[3] for op in ops), default=0) - last_window_end)
    return out


def evaluate(summary, thresholds):
    """Applies the confirmed decision rule; see README.md, "Decision rule"."""
    cell = summary["cells"].get(thresholds["cell"])
    if cell is None:
        return {"applied": False, "reason": f"cell {thresholds['cell']} not in this tier"}
    rw = cell["candidate"]
    checks = {
        "erasure_p95_s": (rw["erasure_ms"]["p95"] / 1000, thresholds["erasure_p95_s"]),
        "memory_writer_stall_p95_s": (
            rw["probe_ms"]["probe_memory_write"]["during"]["p95"] / 1000,
            thresholds["writer_stall_p95_s"],
        ),
        "session_writer_stall_p95_s": (
            rw["probe_ms"]["probe_session_write"]["during"]["p95"] / 1000,
            thresholds["writer_stall_p95_s"],
        ),
    }
    passed = all(v <= limit for v, limit in checks.values())
    gates = {
        "no_failed_erasures": rw["erasures_failed"] == 0,
        "no_failed_ops": all(v == 0 for v in rw["ops_failed"].values())
        and all(v == 0 for v in cell["baseline"]["ops_failed"].values()),
        "no_failed_baseline_erasures": cell["baseline"]["erasures_failed"] == 0,
        "rewrite_leaves_no_residue": rw["residue_occurrences"] == 0,
        "baseline_leaves_residue": cell["baseline"]["residue_occurrences"] > 0,
        "kept_segments_survive": rw["kept_plaintext_occurrences"] > 0 and cell["baseline"]["kept_plaintext_occurrences"] > 0,
        "no_disk_abort": rw["aborted"] is None and cell["baseline"]["aborted"] is None,
        "erasures_completed": rw["erasures"] == rw["erasures_planned"],
        "fixture_vectors_used": rw["open_reembedded"] == 0 and cell["baseline"]["open_reembedded"] == 0,
    }
    return {
        "applied": True,
        "checks": {k: {"measured": v, "limit": lim, "pass": v <= lim} for k, (v, lim) in checks.items()},
        "validity_gates": gates,
        "verdict": (
            "INVALID RUN (a validity gate failed)" if not all(gates.values())
            else "MERGE #325" if passed else "SHIP #328 FIRST"
        ),
    }


def evaluate_keys(summary, thresholds):
    """Applies #328's confirmed rule; see ../2026-11-09-per-segment-keys-overhead/README.md."""
    cell = summary["cells"].get(thresholds["cell"])
    if cell is None:
        return {"applied": False, "reason": f"cell {thresholds['cell']} not in this tier"}
    k, rw, bl = cell["keys"], cell["candidate"], cell["baseline"]

    def p95(arm, kind):
        return arm["probe_ms"][kind]["quiet"]["p95"]

    checks = {
        "ingest_p95_ratio_vs_baseline": (p95(k, "probe_memory_write") / p95(bl, "probe_memory_write"), thresholds["ingest_p95_ratio_max"]),
        "recall_p95_ratio_vs_baseline": (p95(k, "probe_recall") / p95(bl, "probe_recall"), thresholds["recall_p95_ratio_max"]),
        "erasure_p95_ratio_vs_candidate": (k["erasure_ms"]["p95"] / rw["erasure_ms"]["p95"], thresholds["erasure_p95_ratio_max"]),
        "writer_stall_p95_ratio_vs_candidate": (
            k["probe_ms"]["probe_memory_write"]["during"]["p95"] / rw["probe_ms"]["probe_memory_write"]["during"]["p95"],
            thresholds["erasure_p95_ratio_max"],
        ),
        "store_bytes_ratio_vs_baseline": (cell["fixture_keys"]["disk"]["total"] / cell["fixture"]["disk"]["total"], thresholds["store_bytes_ratio_max"]),
        "open_ratio_vs_baseline": (k["open_ms"] / max(1, bl["open_ms"]), thresholds["open_ratio_max"]),
    }
    gates = {
        "keys_jar_has_encrypting_store": k["encrypting_document_store"],
        "keys_writes_no_plaintext": k["kept_plaintext_occurrences"] == 0,
        "baseline_writes_plaintext": bl["kept_plaintext_occurrences"] > 0,
        "keys_leaves_no_residue": k["residue_occurrences"] == 0,
        "no_failed_erasures_or_ops": all(a["erasures_failed"] == 0 and all(v == 0 for v in a["ops_failed"].values()) for a in (k, rw, bl)),
    }
    passed = all(v <= lim for v, lim in checks.values())
    return {
        "applied": True,
        "checks": {name: {"measured": round(v, 4), "limit": lim, "pass": v <= lim} for name, (v, lim) in checks.items()},
        "validity_gates": gates,
        "verdict": (
            "INVALID RUN (a validity gate failed)" if not all(gates.values())
            else "KEYS ACCEPTABLE" if passed else "KEYS FAIL THE OVERHEAD RULE"
        ),
    }


def main():
    results, tier, cells = Path(sys.argv[1]), sys.argv[2], sys.argv[3:]
    summary = {"tier": tier, "machine": (results / "machine.txt").read_text() if (results / "machine.txt").exists() else None, "cells": {}}
    for cell in cells:
        summary["cells"][cell] = {}
        for arm in ARMS:
            run, ops = load(results / cell / arm)
            summary["cells"][cell][arm] = summarize_arm(run, ops)
            key = "fixture_keys" if arm == "keys" else "fixture"
            summary["cells"][cell][key] = {
                k: run["fixture"][k] for k in ("records", "per_segment", "segments", "turns_per_session", "dim")
            } | {"timings": run["fixture"]["timings"], "disk": run["fixture"]["disk"]}
    keys_tier = tier.startswith("keys-")
    thresholds_file = (KEYS_PROTOCOL if keys_tier else HERE) / "thresholds.json"
    thresholds = json.loads(thresholds_file.read_text()) if thresholds_file.exists() else {}
    if thresholds.get("confirmed"):
        summary["decision"] = (evaluate_keys if keys_tier else evaluate)(summary, thresholds)
    else:
        summary["decision"] = {"applied": False, "reason": f"{thresholds_file.name} is not confirmed by the owner"}
    (results / f"summary-{tier}.json").write_text(json.dumps(summary, indent=2) + "\n")

    lines = [f"# Erasure cost, tier `{tier}`", "", "Generated by summarize.py from run.json and ops.csv. Do not edit.", ""]
    lines.append(
        "| cell | arm | erasure p50 ms | erasure p95 ms | write probe p95 ms (quiet) | session probe p95 ms (quiet)"
        " | recall probe p95 ms (quiet) | memories.log bytes before / after | vectors bytes before / after"
        " | generations before / after | residue |"
    )
    lines[-1] += " kept plaintext |"
    lines.append("|---|---|---|---|---|---|---|---|---|---|---|---|")
    for cell in cells:
        for arm in ARMS:
            a = summary["cells"][cell][arm]
            d = a["disk_bytes"]
            p = a["probe_ms"]

            def probe(kind):
                return f"{p[kind]['during']['p95']} ({p[kind]['quiet']['p95']})"

            lines.append(
                f"| {cell} | {arm} | {a['erasure_ms']['p50']} | {a['erasure_ms']['p95']} | "
                f"{probe('probe_memory_write')} | {probe('probe_session_write')} | {probe('probe_recall')} | "
                f"{d['memories_log']['before']} / {d['memories_log']['after']} | "
                f"{d['vectors']['before']} / {d['vectors']['after']} | "
                f"{d['vector_generations']['before']} / {d['vector_generations']['after']} | "
                f"{a['residue_occurrences']} | {a['kept_plaintext_occurrences']} |"
            )
    lines += ["", "Decision: " + json.dumps(summary["decision"]), ""]
    (results / f"summary-{tier}.md").write_text("\n".join(lines))
    print("\n".join(lines))


if __name__ == "__main__":
    main()
