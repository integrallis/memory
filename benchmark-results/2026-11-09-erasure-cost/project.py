#!/usr/bin/env python3
"""Projects bench-box hours for the asynchronous-erasure run (Part 1) and #328 (Part 2).

    python3 project.py            # writes PROJECTION.md beside this file

Inputs: the laptop pilots under raw/ and pricing-2026-11-09.json. Everything else is an
assumption, printed in PROJECTION.md beside the numbers it produces. A projection, not a
measurement: the pilots are 10^3 records on a shared laptop.
"""
import json
import math
from pathlib import Path

HERE = Path(__file__).resolve().parent
RAW = HERE / "raw"
N0 = 1000
BUDGET_USD = 5.0

A = {
    "write_gb_per_s": 1.0,
    "rewrite_gb_per_s": 0.5,
    "scan_gb_per_s": 1.0,
    "copy_gb_per_s": 1.0,
    "disk_cap_gb": 220,
    "margin": 2.0,
    "session_overhead_h": 0.5,
}
NOTES = [
    "Component model, not linear scaling: on the 10^3 laptop pilot every store operation is dominated "
    "by fixed costs (fsync, commit bookkeeping), so a commit is projected as the pilot's fixed cost plus "
    "the bytes it writes at `write_gb_per_s`, and a purge as the pilot's inline-rewrite erasure plus the "
    "whole store's bytes at `rewrite_gb_per_s` (a purge is assumed to be one compaction pass, the same "
    "work #325 did per erasure, independent of how many segments are pending).",
    "A vector generation is the fixture's `vectors/` bytes scaled by N (FLAT: 768 x 4 bytes per record "
    "plus ids, metadata and text).",
    "Hide cost has two scenarios. **A (light):** the candidate's erase call only marks the segment "
    "hidden, 0.05 s flat. **B (heavy):** it costs what main's erase call costs, one full vector "
    "commit. Main's erase call is always B. Which one the candidate is, is unknown until its branch "
    "exists; purge-small measures it.",
    "Fixture build and open scale linearly with N from the pilot (compute-bound).",
    "`margin` multiplies every projected hour (laptop-to-box ratio unknown); `session_overhead_h` covers "
    "provisioning, JDK install, copying the bundle and the 277 MB dataset, deletion and audit "
    "(believed from the bench-box routine, not measured).",
    "The residue scan reads the arm's final data directory once, capped at `disk_cap_gb` by the free-space guard.",
]

# Tier -> list of (cell, candidate pending spec, baseline pending spec, quiet probe rounds).
TIERS = {
    "purge-small": [("10000x10", "1:5,10:5,100:2", "1:5", 10)],
    "purge-mid": [("100000x100", "1:5,10:5,100:2", "1:5", 10)],
    "purge-batch": [("100000x10", "1000:1", "1:5", 10)],
    "purge-large": [("1000000x100", "1:2,10:2", "1:5", 3)],
}


def pct50(values):
    s = sorted(values)
    return s[max(0, math.ceil(0.5 * len(s)) - 1)]


def pilot():
    purge_dir = RAW / "smoke-laptop-purge" / "1000x10"
    inline_dir = RAW / "smoke-laptop-inline"
    fixture = json.loads((purge_dir / "fixture.json").read_text())
    base = json.loads((purge_dir / "baseline" / "run.json").read_text())
    hide = pct50([(h[1] - h[0]) / 1e9 for p in base["pulses"] for h in p["hide_ns"]])
    inline = {}
    for cell in ("1000x10", "1000x100"):
        r = json.loads((inline_dir / cell / "rewrite" / "run.json").read_text())
        inline[cell] = pct50([(e["t1_ns"] - e["t0_ns"]) / 1e9 for e in r["erasure_events"]])
        inline[cell + "_fixture"] = json.loads((inline_dir / cell / "fixture.json").read_text())
    return {
        "fixture": fixture,
        "fixture_s_per_1e3": sum(fixture["timings"].values()) / 1000,
        "open_s_per_1e3": base["open_ms"] / 1000,
        "main_hide_s": hide,
        "inline_erase_s": inline,
        "vectors_bytes_per_1e3": fixture["disk"]["vectors"],
    }


def parse(spec):
    out = []
    for item in spec.split(","):
        p, r = item.split(":")
        out.append((int(p), int(r)))
    return out


def project(cell, cand_spec, base_spec, quiet, pl, scenario):
    n, r = (int(x) for x in cell.split("x"))
    scale = n / N0
    ref = "1000x10" if r == 10 else "1000x100"
    store_gb = pl["inline_erase_s"][ref + "_fixture"]["disk"]["total"] * scale / 1e9
    gen_gb = pl["vectors_bytes_per_1e3"] * scale / 1e9
    commit_s = pl["main_hide_s"] + gen_gb / A["write_gb_per_s"]
    purge_s = pl["inline_erase_s"][ref] + store_gb / A["rewrite_gb_per_s"]
    fixture_s = pl["fixture_s_per_1e3"] * scale
    open_s = pl["open_s_per_1e3"] * scale
    probe_round = max(1.0, commit_s)  # a write probe and a touching recall each commit
    arms = {}
    for arm, spec in (("candidate", cand_spec), ("baseline", base_spec)):
        hide_s = commit_s if (arm == "baseline" or scenario == "B") else 0.05
        pulses = parse(spec)
        hides = sum(p * k for p, k in pulses)
        count = sum(k for _, k in pulses)
        work = hides * hide_s + count * (1 + probe_round)
        if arm == "candidate":
            work += count * purge_s
        commits = hides if hide_s == commit_s else 0
        disk_gb = min(A["disk_cap_gb"], store_gb + gen_gb * (commits + 2 * quiet * 2 + count * 2))
        arms[arm] = open_s + 2 * quiet * probe_round + work + store_gb / A["copy_gb_per_s"] + disk_gb / A["scan_gb_per_s"]
    return {"cell": cell, "fixture_s": fixture_s, "purge_s": purge_s, "commit_s": commit_s, **arms}


def part2(pl):
    # #328 keys tiers run as purge pulses with three arms. The keys arm is projected as the baseline
    # arm with the candidate's pulse schedule and no pass (scenario B hides), and it builds its own
    # fixture.
    out = {}
    tiers = {
        "keys-small": [("10000x100", "1:5,10:5,100:2", 10)],
        "keys-mid": [("100000x10", "1:5,10:5,100:2", 10), ("100000x100", "1:5,10:5,100:2", 10)],
        "keys-large": [("1000000x100", "1:2,10:2", 3)],
    }
    for tier, cells in tiers.items():
        total = 0.0
        for cell, spec, quiet in cells:
            p = project(cell, spec, "1:5", quiet, pl, "B")
            keys = project(cell, spec, spec, quiet, pl, "B")["baseline"]
            total += 2 * p["fixture_s"] + p["baseline"] + p["candidate"] + keys
        out[tier] = total / 3600
    return out


def main():
    pricing = json.loads((HERE / "pricing-2026-11-09.json").read_text())
    rate = float(pricing["server_types"]["ccx33"][0]["price_hourly"]["net"])
    pl = pilot()
    lines = [
        "# Box-hour projection",
        "",
        "Generated by `project.py` from the laptop pilots and `pricing-2026-11-09.json`. Do not edit.",
        "",
        "**A projection, not a measurement.** The stage gates make box data replace it before each larger",
        "spend: `purge-mid` refuses before `purge-small` has a summary, `purge-batch` also needs",
        "`ALLOW_BATCH=1`, and `purge-large` refuses before `purge-mid` has one.",
        "",
        f"Budget approved: USD {BUDGET_USD:.2f} on a ccx33 at USD {rate} per hour net = {BUDGET_USD / rate:.1f} box hours.",
        "",
        "## Part 1, asynchronous erasure",
        "",
        "| tier | cell | fixture s | per-commit s | purge s | candidate arm s (A / B) | baseline arm s | tier hours x margin (A / B) | cost (A / B) |",
        "|---|---|---|---|---|---|---|---|---|",
    ]
    cum = {"A": 0.0, "B": 0.0}
    cum_lines = []
    for tier, cells in TIERS.items():
        for cell, cand, base, quiet in cells:
            pa = project(cell, cand, base, quiet, pl, "A")
            pb = project(cell, cand, base, quiet, pl, "B")
            ha = (pa["fixture_s"] + pa["candidate"] + pa["baseline"]) / 3600 * A["margin"]
            hb = (pb["fixture_s"] + pb["candidate"] + pb["baseline"]) / 3600 * A["margin"]
            cum["A"] += ha
            cum["B"] += hb
            lines.append(
                f"| {tier} | {cell} | {pa['fixture_s']:.0f} | {pa['commit_s']:.2f} | {pa['purge_s']:.1f} | "
                f"{pa['candidate']:.0f} / {pb['candidate']:.0f} | {pa['baseline']:.0f} | {ha:.2f} / {hb:.2f} | "
                f"USD {ha * rate:.2f} / {hb * rate:.2f} |"
            )
            oh = A["session_overhead_h"]
            cum_lines.append(
                f"| through {tier} | {cum['A'] + oh:.2f} | {cum['B'] + oh:.2f} | USD {(cum['A'] + oh) * rate:.2f} | USD {(cum['B'] + oh) * rate:.2f} | "
                f"{'yes' if (cum['B'] + oh) * rate <= BUDGET_USD else 'only under A' if (cum['A'] + oh) * rate <= BUDGET_USD else 'no'} |"
            )
    # Sensitivity: scenario B with every disk bandwidth four times slower than assumed.
    saved = dict(A)
    for k in ("write_gb_per_s", "rewrite_gb_per_s", "scan_gb_per_s", "copy_gb_per_s"):
        A[k] = A[k] / 4
    slow = 0.0
    slow_lines = []
    for tier, cells in TIERS.items():
        for cell, cand, base, quiet in cells:
            ps = project(cell, cand, base, quiet, pl, "B")
            slow += (ps["fixture_s"] + ps["candidate"] + ps["baseline"]) / 3600 * A["margin"]
            slow_lines.append((tier, slow + A["session_overhead_h"]))
    A.clear()
    A.update(saved)
    cum_lines = [
        line.rstrip(" |") + f" | {h:.2f} h, USD {h * rate:.2f} |"
        for line, (_, h) in zip(cum_lines, slow_lines)
    ]
    lines += [
        "",
        "Cumulative, one box session (plus overhead); the last column is scenario B with every disk",
        "bandwidth four times slower than assumed:",
        "",
        "| run through | hours A | hours B | cost A | cost B | within USD 5 (B) | B, disk 4x slower |",
        "|---|---|---|---|---|---|---|",
        *cum_lines,
        "",
        "## Part 2, #328 overhead (blocked until a prototype exists; scenario B)",
        "",
        "| tier | hours x margin | cost |",
        "|---|---|---|",
    ]
    for tier, h in part2(pl).items():
        lines.append(f"| {tier} | {h * A['margin']:.2f} | USD {h * A['margin'] * rate:.2f} |")
    lines += [
        "",
        "Part 2 is not in the USD 5 budget, which covers Part 1.",
        "",
        "## Prices",
        "",
        f"`{pricing['source']}`, read {pricing['read']}, {pricing['currency']}, VAT rate {pricing['vat_rate']}, fsn1, net per hour: "
        + ", ".join(f"{t} {v[0]['price_hourly']['net']}" for t, v in pricing["server_types"].items())
        + ". Specs: "
        + "; ".join(f"{t} {s['cores']} {s['cpu_type']} vCPU, {s['memory']} GB, {s['disk']} GB {s['storage_type']} disk" for t, s in pricing["specs"].items())
        + ".",
        "",
        "## Assumptions",
        "",
        *[f"- `{k}`: {v}" for k, v in A.items()],
        *[f"- {n}" for n in NOTES],
        "",
        "## Pilot inputs (laptop, harness checks, not results)",
        "",
        f"- main's erase call p50 at 10^3 (`raw/smoke-laptop-purge/1000x10/baseline`): {pl['main_hide_s']:.3f} s",
        f"- #325's inline erasure p50 at 10^3 (`raw/smoke-laptop-inline/*/rewrite`): "
        + ", ".join(f"{c} {pl['inline_erase_s'][c]:.3f} s" for c in ("1000x10", "1000x100")),
        f"- fixture build per 10^3 records: {pl['fixture_s_per_1e3']:.2f} s; open per 10^3: {pl['open_s_per_1e3']:.2f} s",
        f"- vector bytes per 10^3 records: {pl['vectors_bytes_per_1e3']}",
    ]
    (HERE / "PROJECTION.md").write_text("\n".join(lines) + "\n")
    print("\n".join(lines))


if __name__ == "__main__":
    main()
