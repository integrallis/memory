#!/usr/bin/env python3
"""Projects bench-box hours for #325 (Part 1) and #328 (Part 2) from the smoke pilot.

    python3 project.py            # writes PROJECTION.md beside this file

Inputs: raw/smoke-laptop/ (the pilot's run.json and fixture.json) and pricing-2026-11-09.json.
Everything else is an assumption, and each one is printed in PROJECTION.md next to the numbers it
produces. This is a projection, not a measurement: the pilot is 10^3 records on a shared laptop,
and every larger number below is an extrapolation of it.
"""
import json
import math
from pathlib import Path

HERE = Path(__file__).resolve().parent
SMOKE = HERE / "raw" / "smoke-laptop"
N0 = 1000

# --- assumptions (each is printed) ---------------------------------------------------------------
ASSUMPTIONS = {
    "scaling": "every smoke duration that touches the whole store (fixture records and vectors, open, "
    "erasure, quiet write and recall probes) scales linearly with records N; session fixture time "
    "scales with segments S",
    "laptop_to_box": "unknown; the table shows 1x and a 2x column",
    "scan_gb_per_s": 1.0,
    "copy_gb_per_s": 1.0,
    "disk_cap_gb": 220,
    "session_overhead_h": 0.5,
    "session_overhead_note": "provision, JDK install, copy bundle (two ~31 MB lib dirs) and the 277 MB "
    "dataset, delete, re-audit: believed from the bench-box routine, not measured",
}
TIERS = {
    "small": ["1000x10", "1000x100", "10000x10", "10000x100", "10000x1000"],
    "mid": ["100000x10", "100000x100", "100000x1000"],
    "large": ["1000000x10", "1000000x100", "1000000x1000"],
}
ERASURES = {"small": 20, "mid": 20, "large": 5}
QUIET_PROBES = {"small": 10, "mid": 10, "large": 3}


def pct50(values):
    s = sorted(values)
    return s[max(0, math.ceil(0.5 * len(s)) - 1)]


def smoke(cell):
    out = {}
    fixture = json.loads((SMOKE / cell / "fixture.json").read_text())
    out["fixture"] = fixture
    for arm in ("baseline", "rewrite"):
        run = json.loads((SMOKE / cell / arm / "run.json").read_text())
        erasure = [(e["t1_ns"] - e["t0_ns"]) / 1e9 for e in run["erasure_events"]]
        probes = {}
        with (SMOKE / cell / arm / "ops.csv").open() as f:
            next(f)
            for line in f:
                kind, _, start, end, _, tag = line.strip().split(",")
                if kind.startswith("probe_") and int(tag) < 0:
                    probes.setdefault(kind, []).append((int(end) - int(start)) / 1e9)
        out[arm] = {
            "erasure_p50_s": pct50(erasure),
            "open_s": run["open_ms"] / 1000,
            "quiet_probe_round_s": max(pct50(v) for v in probes.values()),
            "wall_s": run["wall_ms"] / 1000,
            "disk_after_bytes": run["disk_after"]["total"],
        }
    return out


def reference(r):
    # 1000x1000 has one segment, so it is not a smoke cell; R=1000 cells use the R=100 pilot.
    return "1000x10" if r == 10 else "1000x100"


def project_cell(cell, erasures, quiet_probes, ref):
    n, r = (int(x) for x in cell.split("x"))
    s = n // r
    f = ref["fixture"]
    scale = n / N0
    fixture_s = (f["timings"]["records_ms"] + f["timings"]["vectors_ms"]) / 1000 * scale + f["timings"][
        "sessions_ms"
    ] / 1000 * s / f["segments"]
    fixture_gb = f["disk"]["total"] / 1e9 * scale
    arms = {}
    for arm in ("baseline", "rewrite"):
        a = ref[arm]
        erase = a["erasure_p50_s"] * scale
        probe_round = max(1.0, a["quiet_probe_round_s"] * scale)
        run_s = (
            a["open_s"] * scale
            + 2 * quiet_probes * probe_round  # quiet probe rounds before and after
            + 20  # 10 s background-only before and after
            + erasures * (erase + 1 + 0.05)
        )
        disk_gb = min(ASSUMPTIONS["disk_cap_gb"], a["disk_after_bytes"] / 1e9 * scale * max(1.0, run_s / a["wall_s"]))
        arms[arm] = run_s + fixture_gb / ASSUMPTIONS["copy_gb_per_s"] + disk_gb / ASSUMPTIONS["scan_gb_per_s"]
    return {"cell": cell, "fixture_s": fixture_s, "baseline_s": arms["baseline"], "rewrite_s": arms["rewrite"]}


def main():
    pricing = json.loads((HERE / "pricing-2026-11-09.json").read_text())
    refs = {c: smoke(c) for c in ("1000x10", "1000x100")}
    rows, totals = [], {}
    for tier, cells in TIERS.items():
        total = 0.0
        for cell in cells:
            r = int(cell.split("x")[1])
            p = project_cell(cell, ERASURES[tier], QUIET_PROBES[tier], refs[reference(r)])
            rows.append((tier, p))
            total += p["fixture_s"] + p["baseline_s"] + p["rewrite_s"]
        totals[tier] = total / 3600

    # Part 2 (#328): three arms (baseline, rewrite, keys) on the R=100 column; the keys arm's
    # erasure is projected as the baseline's (a key destroyed plus one small rewrite), its fixture
    # as a second fixture build (an encrypted store cannot share the plaintext fixture).
    part2 = {}
    keys_tiers = {"keys-small": ("small", ["10000x100"]), "keys-mid": ("mid", ["100000x10", "100000x100"]),
                  "keys-large": ("large", ["1000000x100"])}
    for keys_tier, (tier, cells) in keys_tiers.items():
        part2[keys_tier] = 0.0
        for cell in cells:
            r = int(cell.split("x")[1])
            p = project_cell(cell, ERASURES[tier], QUIET_PROBES[tier], refs[reference(r)])
            part2[keys_tier] += (2 * p["fixture_s"] + 2 * p["baseline_s"] + p["rewrite_s"]) / 3600

    price = {t: float(v[0]["price_hourly"]["net"]) for t, v in pricing["server_types"].items()}
    oh = ASSUMPTIONS["session_overhead_h"]

    def money(h):
        return " / ".join(f"{t} {pricing['currency']} {h * price[t]:.2f}" for t in ("ccx33", "cpx62"))

    lines = [
        "# Box-hour projection",
        "",
        "Generated by `project.py` from `raw/smoke-laptop/` and `pricing-2026-11-09.json`. Do not edit.",
        "",
        "**A projection, not a measurement.** The only inputs measured are the 10^3-record smoke pilot",
        "on the development laptop; everything larger is a linear extrapolation of it, under the",
        "assumptions listed at the end. The staged runner exists so that this projection is replaced by",
        "box data before each larger spend: `mid` refuses to start before `small` has a summary, and",
        "`large` before `mid` has one.",
        "",
        "## Part 1, #325 erasure cost (two arms)",
        "",
        "| tier | cell | fixture build s | baseline arm s | rewrite arm s |",
        "|---|---|---|---|---|",
    ]
    for tier, p in rows:
        lines.append(
            f"| {tier} | {p['cell']} | {p['fixture_s']:.0f} | {p['baseline_s']:.0f} | {p['rewrite_s']:.0f} |"
        )
    lines += ["", "| tier | box hours at 1x | at 2x | with session overhead (2x + " + f"{oh} h) | cost at 2x + overhead |", "|---|---|---|---|---|"]
    for tier, h in totals.items():
        lines.append(f"| {tier} | {h:.2f} | {2 * h:.2f} | {2 * h + oh:.2f} | {money(2 * h + oh)} |")
    both = totals["small"] + totals["mid"]
    lines.append(f"| small + mid (one session) | {both:.2f} | {2 * both:.2f} | {2 * both + oh:.2f} | {money(2 * both + oh)} |")
    lines += [
        "",
        "## Part 2, #328 overhead (three arms; tiers keys-small, keys-mid, keys-large of run.sh)",
        "",
        "Blocked until a per-segment-keys prototype exists; projected with the same model, the keys",
        "arm's erasure taken as the baseline's and its fixture built separately.",
        "",
        "| tier | box hours at 1x | at 2x + overhead | cost at 2x + overhead |",
        "|---|---|---|---|",
    ]
    for tier, h in part2.items():
        lines.append(f"| {tier} | {h:.2f} | {2 * h + oh:.2f} | {money(2 * h + oh)} |")
    lines += [
        "",
        "## Prices",
        "",
        f"From `{pricing['source']}`, read {pricing['read']}, currency {pricing['currency']}, VAT rate "
        f"{pricing['vat_rate']}, location fsn1, net per hour: "
        + ", ".join(f"{t} {price[t]}" for t in price)
        + ". Specs from `hcloud server-type describe`: "
        + "; ".join(
            f"{t} {s['cores']} {s['cpu_type']} vCPU, {s['memory']} GB, {s['disk']} GB {s['storage_type']} disk"
            for t, s in pricing["specs"].items()
        )
        + ".",
        "",
        "## Assumptions",
        "",
    ]
    for k, v in ASSUMPTIONS.items():
        lines.append(f"- `{k}`: {v}")
    lines += [
        "- the residue scan reads the arm's final data directory once; the baseline's directory is",
        "  projected from the pilot's growth per second of run, scaled by N and capped at `disk_cap_gb`",
        "  by the runner's free-space guard",
        "- not included: time to write the control record, and any re-run",
        "",
        "## Pilot inputs",
        "",
        "| smoke cell | arm | erasure p50 s | open s | quiet probe round s | run wall s |",
        "|---|---|---|---|---|---|",
    ]
    for cell, ref in refs.items():
        for arm in ("baseline", "rewrite"):
            a = ref[arm]
            lines.append(
                f"| {cell} | {arm} | {a['erasure_p50_s']:.3f} | {a['open_s']:.3f} | {a['quiet_probe_round_s']:.3f} | {a['wall_s']:.1f} |"
            )
    (HERE / "PROJECTION.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
