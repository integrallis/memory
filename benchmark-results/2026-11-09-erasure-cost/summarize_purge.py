#!/usr/bin/env python3
"""#317 asynchronous erasure: derives every reported number from raw run.json + ops.csv.

    ARMS="baseline candidate" python3 summarize_purge.py <results-dir> <tier> <cell> [<cell> ...]

Writes <results-dir>/summary-<tier>.json and .md. Definitions: README.md ("Metrics"); this file
is their only implementation. Percentiles are nearest-rank. The decision rule is applied only when
thresholds.json has "confirmed": true.
"""
import csv
import json
import math
import os
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent
ARMS = tuple(os.environ.get("ARMS", "baseline candidate").split())
PROBES = ("probe_memory_write", "probe_session_write", "probe_recall")
HIDE_TAG = 1_000_000


def pct(values, p):
    if not values:
        return None
    ordered = sorted(values)
    return ordered[max(0, math.ceil(p * len(ordered)) - 1)]


def ms(ns):
    return None if ns is None else round(ns / 1e6, 3)


def stats(values):
    return {"n": len(values), "p50": ms(pct(values, 0.5)), "p95": ms(pct(values, 0.95)), "max": ms(max(values) if values else None)}


def load(run_dir):
    run = json.loads((run_dir / "run.json").read_text())
    ops = []
    with (run_dir / "ops.csv").open() as f:
        for row in csv.DictReader(f):
            ops.append((row["kind"], int(row["start_ns"]), int(row["end_ns"]), row["ok"] == "1", int(row["tag"])))
    return run, ops


def summarize_arm(run, ops):
    pulses = run["pulses"]
    by_p = sorted({p["pending"] for p in pulses})
    out = {
        "arm": run["arm"],
        "pulses": len(pulses),
        "aborted": run.get("aborted"),
        "open_ms": run["open_ms"],
        "open_reembedded": run["open_reembedded"],
        "ops_failed": run["ops_failed"],
        "hide_failures": sum(p["hide_failures"] for p in pulses),
        "hides": sum(p["pending"] for p in pulses),
        "hidden_immediately": sum(p["hidden_immediately"] for p in pulses),
        "purge_failures": sum(1 for p in pulses if not p["purge_ok"]),
        "purge_completions": sorted({str(p["purge_completion"])[:200] for p in pulses})[:5],
        "residue_occurrences": run["residue"]["occurrences"],
        "kept_plaintext_occurrences": run["kept_plaintext"]["occurrences"],
        "erase_call_ms": {},
        "purge_ms": {},
        "probe_during_purge_ms": {},
        "probe_during_erase_call_ms": {},
        "probe_quiet_ms": {},
        "disk_bytes": {"before": run["disk_before"], "after": run["disk_after"]},
        "disk_per_p": {},
    }
    out["fixture_disk_total"] = run["fixture"]["disk"]["total"]
    out["end_to_end_ms"] = {}
    for P in by_p:
        group = [p for p in pulses if p["pending"] == P]
        totals = [
            sum(h[1] - h[0] for h in p["hide_ns"]) + (p["purge_t1_ns"] - p["purge_t0_ns"]) for p in group
        ]
        out["end_to_end_ms"][str(P)] = ms(max(totals))
    hides_all = [h[1] - h[0] for p in pulses for h in p["hide_ns"]]
    out["erase_call_ms"]["all"] = stats(hides_all)
    # Amendment 2026-11-09: erase calls issued while a pass runs (probe_erase, tag = pulse). The
    # confirmed erase-call threshold is evaluated over these and the pulse hides together.
    during = [op[2] - op[1] for op in ops if op[0] == "probe_erase" and 0 <= op[4] < HIDE_TAG]
    out["erase_call_ms"]["during_purge"] = stats(during)
    out["erase_call_ms"]["quiet_and_during_purge"] = stats(hides_all + during)
    out["probe_erases"] = run.get("probe_erases", 0)
    out["probe_erases_hidden_immediately"] = run.get("probe_erases_hidden_immediately", 0)
    out["probe_erase_failures"] = run.get("probe_erase_failures", 0)
    out["drain_completion"] = str(run.get("drain_completion", ""))[:200]
    for P in by_p:
        group = [p for p in pulses if p["pending"] == P]
        idx = {p["pulse"] for p in group}
        out["erase_call_ms"][str(P)] = stats([h[1] - h[0] for p in group for h in p["hide_ns"]])
        out["purge_ms"][str(P)] = stats([p["purge_t1_ns"] - p["purge_t0_ns"] for p in group])
        out["probe_during_purge_ms"][str(P)] = {
            kind: stats([op[2] - op[1] for op in ops if op[0] == kind and op[4] in idx]) for kind in PROBES
        }
        out["disk_per_p"][str(P)] = [
            {k: p[k]["total"] for k in ("disk_before_hide", "disk_after_hide", "disk_after_purge")} for p in group
        ]
    for kind in PROBES:
        out["probe_during_erase_call_ms"][kind] = stats([op[2] - op[1] for op in ops if op[0] == kind and op[4] >= HIDE_TAG])
        out["probe_quiet_ms"][kind] = stats([op[2] - op[1] for op in ops if op[0] == kind and op[4] < 0])
    return out


def worst_p95(arm, kind):
    values = [arm["probe_during_purge_ms"][P][kind]["p95"] for P in arm["probe_during_purge_ms"]]
    values = [v for v in values if v is not None]
    return max(values) if values else None


def evaluate(summary, t):
    """README.md, "Decision rule"."""
    # The stall rule lives in the tier holding the stall cell (purge-mid); each purge bound in the
    # tier holding its cell (purge-batch, purge-large). A tier evaluates what it holds.
    checks = {}
    cell = summary["cells"].get(t["stall_cell"])
    if cell is not None:
        c = cell["candidate"]
        # Clarified 2026-11-09: quiet hides and erase calls during a running pass, together.
        checks["erase_call_p95_s"] = (
            c["erase_call_ms"]["quiet_and_during_purge"]["p95"] / 1000, t["erase_call_p95_s"])
        checks["write_stall_p95_s_worst_P"] = (worst_p95(c, "probe_memory_write") / 1000, t["writer_stall_p95_s"])
        checks["session_stall_p95_s_worst_P"] = (worst_p95(c, "probe_session_write") / 1000, t["writer_stall_p95_s"])
    for key in ("purge_bound_mid", "purge_bound_large"):
        bound = t[key]
        bcell = summary["cells"].get(bound["cell"])
        if bcell is not None and str(bound["pending"]) in bcell["candidate"]["purge_ms"]:
            checks[f"{key}_max_s"] = (bcell["candidate"]["purge_ms"][str(bound["pending"])]["max"] / 1000, bound["max_s"])
    if not checks:
        return {"applied": False, "reason": "no thresholded cell in this tier"}
    gates = {}
    for name, cl in summary["cells"].items():
        c, b = cl["candidate"], cl["baseline"]
        gates[name] = {
            "candidate_purges_without_failure": c["purge_failures"] == 0,
            "candidate_leaves_no_residue": c["residue_occurrences"] == 0,
            "baseline_leaves_residue": b["residue_occurrences"] > 0,
            "kept_segments_survive": c["kept_plaintext_occurrences"] > 0 and b["kept_plaintext_occurrences"] > 0,
            "hidden_immediately": all(a["hidden_immediately"] == a["hides"] for a in (c, b))
            and all(a["probe_erases_hidden_immediately"] == a["probe_erases"] for a in (c, b)),
            "candidate_erases_during_pass": c["probe_erases"] > 0 and c["probe_erase_failures"] == 0,
            "candidate_drain_ok": not c["drain_completion"].startswith("FAILED"),
            "no_failed_calls_or_ops": all(a["hide_failures"] == 0 and all(v == 0 for v in a["ops_failed"].values()) for a in (c, b)),
            "no_disk_abort": c["aborted"] is None and b["aborted"] is None,
            "fixture_vectors_used": c["open_reembedded"] == 0 and b["open_reembedded"] == 0,
        }
    valid = all(all(g.values()) for g in gates.values())
    passed = all(v <= lim for v, lim in checks.values())
    return {
        "applied": True,
        "checks": {k: {"measured": round(v, 3), "limit": lim, "pass": v <= lim} for k, (v, lim) in checks.items()},
        "validity_gates": gates,
        "verdict": "INVALID RUN (a validity gate failed)" if not valid else "PASS (this tier's checks)" if passed else "FAIL (this tier's checks)",
    }


def end_to_end(arm, P):
    """Per pulse: erase calls plus the background pass, ms; max over pulses of that P."""
    return arm["end_to_end_ms"].get(P)


def evaluate_keys(summary, t):
    """#328, ../2026-11-09-per-segment-keys-overhead/README.md, "Decision rule"."""
    cell = summary["cells"].get(t["cell"])
    if cell is None:
        return {"applied": False, "reason": f"cell {t['cell']} not in this tier"}
    k, c, b = cell["keys"], cell["candidate"], cell["baseline"]

    def quiet(arm, kind):
        return arm["probe_quiet_ms"][kind]["p95"]

    def stall(arm):
        values = [arm["probe_during_purge_ms"][P]["probe_memory_write"]["p95"] for P in arm["probe_during_purge_ms"]]
        values += [arm["probe_during_erase_call_ms"]["probe_memory_write"]["p95"]]
        return max(v for v in values if v is not None)

    checks = {
        "ingest_p95_ratio_vs_baseline": (quiet(k, "probe_memory_write") / quiet(b, "probe_memory_write"), t["ingest_p95_ratio_max_vs_baseline"]),
        "recall_p95_ratio_vs_baseline": (quiet(k, "probe_recall") / quiet(b, "probe_recall"), t["recall_p95_ratio_max_vs_baseline"]),
        "store_bytes_ratio_vs_baseline": (k["fixture_disk_total"] / b["fixture_disk_total"], t["store_bytes_ratio_max_vs_baseline"]),
        "open_ratio_vs_baseline": (k["open_ms"] / max(1, b["open_ms"]), t["open_ratio_max_vs_baseline"]),
        "write_stall_p95_ratio_vs_candidate": (stall(k) / stall(c), t["write_stall_p95_ratio_max_vs_candidate"]),
    }
    for P in c["end_to_end_ms"]:
        if P in k["end_to_end_ms"]:
            checks[f"erasure_end_to_end_ratio_vs_candidate_P{P}"] = (
                k["end_to_end_ms"][P] / c["end_to_end_ms"][P], t["erasure_end_to_end_ratio_max_vs_candidate"])
    gates = {
        "keys_jar_has_encrypting_store": k["arm"].get("encrypting_document_store", False),
        "keys_writes_no_plaintext": k["kept_plaintext_occurrences"] == 0,
        "baseline_writes_plaintext": b["kept_plaintext_occurrences"] > 0,
        "keys_leaves_no_residue": k["residue_occurrences"] == 0,
        "candidate_leaves_no_residue": c["residue_occurrences"] == 0,
        "no_failures": all(a["hide_failures"] == 0 and a["purge_failures"] == 0 and all(v == 0 for v in a["ops_failed"].values()) for a in (k, c, b)),
        "no_disk_abort": all(a["aborted"] is None for a in (k, c, b)),
    }
    valid = all(gates.values())
    passed = all(v <= lim for v, lim in checks.values())
    return {
        "applied": True,
        "checks": {name: {"measured": round(v, 4), "limit": lim, "pass": v <= lim} for name, (v, lim) in checks.items()},
        "validity_gates": gates,
        "verdict": "INVALID RUN (a validity gate failed)" if not valid else "KEYS ACCEPTABLE" if passed else "KEYS FAIL THE OVERHEAD RULE",
    }


def main():
    results, tier, cells = Path(sys.argv[1]), sys.argv[2], sys.argv[3:]
    summary = {"tier": tier, "cells": {}}
    for cell in cells:
        summary["cells"][cell] = {arm: summarize_arm(*load(results / cell / arm)) for arm in ARMS}
    keys_tier = tier.startswith("keys-")
    t_file = (HERE.parent / "2026-11-09-per-segment-keys-overhead" if keys_tier else HERE) / "thresholds.json"
    t = json.loads(t_file.read_text()) if t_file.exists() else {}
    if t.get("confirmed"):
        summary["decision"] = (evaluate_keys if keys_tier else evaluate)(summary, t)
    else:
        summary["decision"] = {"applied": False, "reason": f"{t_file.parent.name}/thresholds.json is not confirmed by the owner"}
    (results / f"summary-{tier}.json").write_text(json.dumps(summary, indent=2) + "\n")

    lines = [f"# Asynchronous erasure, tier `{tier}`", "", "Generated by summarize_purge.py from run.json and ops.csv. Do not edit.", ""]
    lines.append("| cell | arm | P | erase call p95 ms (hides) | purge p50 / max ms | write probe p95 during purge ms | session probe p95 ms | recall probe p95 ms |")
    lines.append("|---|---|---|---|---|---|---|---|")
    for cell in cells:
        for arm in ARMS:
            a = summary["cells"][cell][arm]
            for P, purge in a["purge_ms"].items():
                pr = a["probe_during_purge_ms"][P]
                lines.append(
                    f"| {cell} | {arm} | {P} | {a['erase_call_ms'][P]['p95']} | {purge['p50']} / {purge['max']} | "
                    f"{pr['probe_memory_write']['p95']} | {pr['probe_session_write']['p95']} | {pr['probe_recall']['p95']} |"
                )
    lines += ["", "| cell | arm | erase calls during a pass: n, p95 ms | all erase calls p95 ms |", "|---|---|---|---|"]
    for cell in cells:
        for arm in ARMS:
            e = summary["cells"][cell][arm]["erase_call_ms"]
            lines.append(f"| {cell} | {arm} | {e['during_purge']['n']}, {e['during_purge']['p95']} | {e['quiet_and_during_purge']['p95']} |")
    lines += ["", "| cell | arm | quiet write / session / recall p95 ms | disk total before / after | residue | kept plaintext | hidden / hides |", "|---|---|---|---|---|---|---|"]
    for cell in cells:
        for arm in ARMS:
            a = summary["cells"][cell][arm]
            q = a["probe_quiet_ms"]
            lines.append(
                f"| {cell} | {arm} | {q['probe_memory_write']['p95']} / {q['probe_session_write']['p95']} / {q['probe_recall']['p95']} | "
                f"{a['disk_bytes']['before']['total']} / {a['disk_bytes']['after']['total']} | {a['residue_occurrences']} | "
                f"{a['kept_plaintext_occurrences']} | {a['hidden_immediately']} / {a['hides']} |"
            )
    lines += ["", "Decision: " + json.dumps(summary["decision"]), ""]
    (results / f"summary-{tier}.md").write_text("\n".join(lines))
    print("\n".join(lines))


if __name__ == "__main__":
    main()
