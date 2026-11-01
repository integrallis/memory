#!/usr/bin/env python3
"""Summarise n replicates of one benchmark arm: per-run scores, mean, sd, 95% t-interval, per-sample table.

Every headline cell needs n >= 3 on one jar. W0 (benchmark-results/2026-10-31-w0-rebaseline) ran its
three replicates by hand across two boxes and computed the mean and sd by hand; the campaign's
resolution at n=3 is +-2.9 (E104). Nobody should do that arithmetic again, and nobody should be able
to quote a mean over two replicates as if it were over three.

Input is a manifest, `replicates.json`, written by replicates.sh as it runs (or by hand for runs that
predate it), listing what was REQUESTED, not only what finished:

    {"arm": "cr-headline-deployable", "competency": "Conflict_Resolution", "requested": 3,
     "replicates": [{"label": "w0-r1", "dir": "raw/r1-ccx33", "box_type": "ccx33"}, ...]}

Each replicate directory holds the harness's `results_<competency>_*.json` (the final file; a
`partial_` checkpoint is never a result), the arm log from runarm.sh, and `deployed.txt` with the
jar's sha256 and commit. Everything printed is read from those files; nothing is recalled.

A replicate without a final results file is reported as MISSING with the reason the log gives, it is
never dropped from the table, and the headline says "n=2 of 3 requested". The process exits 1 so a
driver cannot read a short mean as a complete one. A replicate whose harness recorded failed
questions is reported as DAMAGED and kept out of the mean -- the harness itself says such a run is
not comparable to one that saw none -- with its score shown beside the others.

    python3 summarize_replicates.py --manifest <dir>/replicates.json [--arm <arm.json>] [--requested N]

Writes summary.json and summary.md beside the manifest (or under --out) and prints the table.
"""

import argparse
import collections
import glob
import json
import math
import os
import statistics
import sys

# Two-sided 95% Student t critical values by degrees of freedom; 1.960 beyond the table.
T95 = {1: 12.706, 2: 4.303, 3: 3.182, 4: 2.776, 5: 2.571, 6: 2.447, 7: 2.365, 8: 2.306,
       9: 2.262, 10: 2.228, 11: 2.201, 12: 2.179, 13: 2.160, 14: 2.145, 15: 2.131, 16: 2.120,
       17: 2.110, 18: 2.101, 19: 2.093, 20: 2.086, 21: 2.080, 22: 2.074, 23: 2.069, 24: 2.064,
       25: 2.060, 26: 2.056, 27: 2.052, 28: 2.048, 29: 2.045, 30: 2.042}


def t95(df):
    return T95.get(df, 1.960) if df >= 1 else None


def read_deployed(directory):
    """`deployed.txt` as written by replicates.sh prepare / bench-box.sh deploy: key=value lines."""
    path = os.path.join(directory, "deployed.txt")
    out = {}
    if os.path.exists(path):
        for line in open(path, encoding="utf-8"):
            key, sep, value = line.strip().partition("=")
            if sep:
                out[key] = value
    return out


def failure_reason(directory):
    """What the arm log says about how the run ended, when there is no result to read."""
    for log in sorted(glob.glob(os.path.join(directory, "arm-*.log"))):
        text = open(log, encoding="utf-8", errors="replace").read()
        if "ARM FAILED" in text:
            for line in text.splitlines():
                if "FAILED rc=" in line:
                    return f"arm failed ({line.split('FAILED ')[1].split(':')[0]}), see {os.path.basename(log)}"
            return f"arm failed, see {os.path.basename(log)}"
        if "PREFLIGHT FAILED" in text:
            return f"preflight failed, see {os.path.basename(log)}"
        if "START:" in text and "OK:" not in text:
            return f"arm log ends without an exit line (killed, or still running), see {os.path.basename(log)}"
    if glob.glob(os.path.join(directory, "partial_*.json")):
        return "only a partial checkpoint exists; the arm did not finish"
    if not os.path.isdir(directory):
        return "replicate directory does not exist"
    return "no results file"


def per_sample(result):
    """Mean SubEM (x100) per sample, in the harness's sample order, labelled by source."""
    rows = collections.defaultdict(list)
    for r in result.get("individual_results", []):
        rows[r["sample_idx"]].append(r["subem"])
    ordered = collections.OrderedDict()
    sources = result.get("per_source") or {}
    # per_source is keyed by source name; recover the name for each index from the questions'
    # order of appearance when the harness recorded it, otherwise fall back to the index.
    names = {}
    for r in result.get("individual_results", []):
        if "source" in r and r["sample_idx"] not in names:
            names[r["sample_idx"]] = r["source"]
    for idx in sorted(rows):
        label = names.get(idx, f"s{idx}")
        ordered[label] = round(100.0 * sum(rows[idx]) / len(rows[idx]), 2)
    return ordered, sources


def summarise_replicate(entry, base):
    directory = os.path.join(base, entry["dir"])
    out = {"label": entry["label"], "dir": entry["dir"], "box_type": entry.get("box_type", "unknown")}
    deployed = read_deployed(directory)
    out["jar_sha256"] = entry.get("jar_sha256") or deployed.get("sha256", "")
    out["commit"] = entry.get("commit") or deployed.get("commit") or deployed.get("source", "")
    files = sorted(f for f in glob.glob(os.path.join(directory, "results_*.json")))
    if not files:
        out["status"] = "missing"
        out["reason"] = failure_reason(directory)
        return out
    if len(files) > 1:
        out["note"] = f"{len(files)} results files; using the newest"
    path = files[-1]
    result = json.load(open(path, encoding="utf-8"))
    config = result.get("config") or {}
    server = result.get("server_config") or {}
    after = result.get("server_config_after") or {}
    samples, _ = per_sample(result)
    failures = result.get("question_failures", 0) or 0
    out.update({
        "status": "damaged" if failures else "ok",
        "results_file": os.path.relpath(path, base),
        "run_tag": result.get("run_tag"),
        "timestamp": result.get("timestamp"),
        "subem": round(100.0 * result["final_subem"], 2),
        "f1": round(100.0 * result["final_f1"], 2),
        "questions": result.get("num_evaluated", len(result.get("individual_results", []))),
        "question_failures": failures,
        "openai_retries": result.get("openai_retries", 0),
        "prompt": config.get("prompt"),
        "reader_model": config.get("model"),
        "reader_models_resolved": result.get("reader_models_resolved"),
        "server": {k: server.get(k, "") for k in ("build", "retrieval", "index", "embedder", "facts",
                                                   "factsModel", "supersede")},
        "server_after": {k: after.get(k, "") for k in ("factsModelResolved", "factsResponseMismatches",
                                                        "factsCallFailures")} if after else None,
        "per_sample": samples,
    })
    if failures:
        out["reason"] = f"{failures} failed question(s); kept out of the mean"
    return out


def arm_mismatches(arm, replicates):
    """Where a replicate's recorded config disagrees with the arm definition. Warnings, not errors:
    the committed W0 runs predate the pinned reader and must still be summarisable, with the
    difference named."""
    wanted = {}
    harness = arm.get("harness", [])
    i = 0
    while i < len(harness):
        token = harness[i]
        if token.startswith("--"):
            key = token[2:].replace("-", "_")
            if i + 1 < len(harness) and not harness[i + 1].startswith("--"):
                wanted[key] = harness[i + 1]
                i += 2
                continue
            wanted[key] = True
        i += 1
    if "competency" in arm:
        wanted["competency"] = arm["competency"]
    found = []
    for rep in replicates:
        if rep["status"] == "missing":
            continue
        result = json.load(open(os.path.join(base_dir, rep["results_file"]), encoding="utf-8"))
        config = result.get("config") or {}
        for key, value in wanted.items():
            actual = config.get(key)
            if actual is None:
                continue
            if str(actual) != str(value):
                found.append(f"{rep['label']}: {key} arm={value!r} run={actual!r}")
        want_require = sorted(f"{k}={v}" for k, v in (arm.get("require") or {}).items())
        have_require = sorted(config.get("require") or [])
        if want_require != have_require:
            found.append(f"{rep['label']}: require arm={want_require} run={have_require}")
    return found


def aggregate(replicates, requested):
    ok = [r for r in replicates if r["status"] == "ok"]
    scores = [r["subem"] for r in ok]
    f1s = [r["f1"] for r in ok]
    n = len(scores)
    agg = {"requested": requested, "completed": n,
           "missing": [r["label"] for r in replicates if r["status"] == "missing"],
           "damaged": [r["label"] for r in replicates if r["status"] == "damaged"]}
    if n:
        agg["subem_mean"] = round(statistics.mean(scores), 2)
        agg["f1_mean"] = round(statistics.mean(f1s), 2)
    if n >= 2:
        sd = statistics.stdev(scores)
        half = t95(n - 1) * sd / math.sqrt(n)
        agg.update({"subem_sd": round(sd, 2), "f1_sd": round(statistics.stdev(f1s), 2),
                    "t95_df": n - 1, "t95_half_width": round(half, 2),
                    "subem_ci95": [round(agg["subem_mean"] - half, 2), round(agg["subem_mean"] + half, 2)]})
    else:
        agg.update({"subem_sd": None, "f1_sd": None, "t95_df": None, "t95_half_width": None,
                    "subem_ci95": None})
    labels = []
    for r in ok:
        for label in r["per_sample"]:
            if label not in labels:
                labels.append(label)
    agg["per_sample_mean"] = {
        label: round(statistics.mean([r["per_sample"][label] for r in ok if label in r["per_sample"]]), 2)
        for label in labels} if ok else {}
    return agg


def markdown(manifest, replicates, agg, mismatches):
    labels = list(agg["per_sample_mean"])
    short = [l.replace("factconsolidation_", "") for l in labels]
    lines = [f"# {manifest.get('arm', 'arm')} — {manifest.get('competency', '')}, "
             f"{agg['completed']} of {agg['requested']} requested replicates", ""]
    head = "| replicate | box | jar | commit | prompt | reader | SubEM | F1 | " + " | ".join(short) + " |"
    lines += [head, "|" + "---|" * (8 + len(short))]
    for r in replicates:
        if r["status"] == "missing":
            lines.append(f"| {r['label']} | {r['box_type']} | {r['jar_sha256'][:12]} | {r['commit'][:40]} "
                         f"| — | — | **MISSING** | — | " + " | ".join("—" for _ in short)
                         + f" | ← {r['reason']}")
            continue
        mark = " †" if r["status"] == "damaged" else ""
        reader = r["reader_model"] or ""
        resolved = r.get("reader_models_resolved") or {}
        if resolved and set(resolved) != {reader}:
            reader += f" (served: {', '.join(resolved)})"
        cells = [f"{r['per_sample'].get(l, float('nan')):.0f}" for l in labels]
        lines.append(f"| {r['label']}{mark} | {r['box_type']} | {r['jar_sha256'][:12]} | {r['commit'][:40]} "
                     f"| {r['prompt']} | {reader} | {r['subem']:.2f} | {r['f1']:.2f} | " + " | ".join(cells) + " |")
    if agg["completed"]:
        sd = f" ± {agg['subem_sd']:.2f}" if agg["subem_sd"] is not None else ""
        ci = (f", 95% t-interval [{agg['subem_ci95'][0]:.2f}, {agg['subem_ci95'][1]:.2f}] (df={agg['t95_df']})"
              if agg["subem_ci95"] else ", no interval at n=1")
        cells = [f"{agg['per_sample_mean'][l]:.1f}" for l in labels]
        lines.append(f"| **mean{sd} (n={agg['completed']} of {agg['requested']})** | | | | | | "
                     f"**{agg['subem_mean']:.2f}** | {agg['f1_mean']:.2f} | " + " | ".join(cells) + " |")
        lines += ["", f"SubEM mean {agg['subem_mean']:.2f}{sd}{ci}; F1 mean {agg['f1_mean']:.2f}"
                  + (f" ± {agg['f1_sd']:.2f}" if agg["f1_sd"] is not None else "") + "."]
    if agg["missing"]:
        lines += ["", f"**{len(agg['missing'])} of {agg['requested']} requested replicates MISSING** "
                      f"({', '.join(agg['missing'])}). The mean above is over {agg['completed']} runs and "
                      "must not be quoted as the arm's n=" + str(agg["requested"]) + " value."]
    if agg["damaged"]:
        lines += ["", f"† damaged: {', '.join(agg['damaged'])} recorded failed questions and are kept out "
                      "of the mean; the harness marks such a run as not comparable to one that saw none."]
    if mismatches:
        lines += ["", "Arm definition versus recorded run configuration (warnings):"]
        lines += [f"- {m}" for m in mismatches]
    lines += ["", "Columns are the harness's sample order; every number is read from the results files "
                  "named in summary.json."]
    return "\n".join(lines) + "\n"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--manifest", required=True)
    ap.add_argument("--arm", help="arm.json to check the recorded configuration against")
    ap.add_argument("--requested", type=int, help="override the manifest's requested count")
    ap.add_argument("--out", help="directory for summary.json / summary.md (default: beside the manifest)")
    ap.add_argument("--quiet", action="store_true")
    args = ap.parse_args()

    global base_dir
    manifest = json.load(open(args.manifest, encoding="utf-8"))
    base_dir = os.path.dirname(os.path.abspath(args.manifest))
    requested = args.requested or manifest.get("requested") or len(manifest["replicates"])
    replicates = [summarise_replicate(e, base_dir) for e in manifest["replicates"]]
    # Requested replicates that never even produced a directory entry are missing too.
    for i in range(len(replicates), requested):
        replicates.append({"label": f"(replicate {i + 1})", "dir": "", "box_type": "—", "jar_sha256": "",
                           "commit": "", "status": "missing", "reason": "never started"})
    agg = aggregate(replicates, requested)
    mismatches = []
    arm = None
    if args.arm:
        arm = json.load(open(args.arm, encoding="utf-8"))
        mismatches = arm_mismatches(arm, replicates)
    out_dir = args.out or base_dir
    os.makedirs(out_dir, exist_ok=True)
    summary = {"manifest": os.path.relpath(args.manifest, out_dir), "arm": manifest.get("arm"),
               "arm_file": args.arm, "competency": manifest.get("competency"),
               "aggregate": agg, "replicates": replicates, "arm_mismatches": mismatches}
    with open(os.path.join(out_dir, "summary.json"), "w", encoding="utf-8") as f:
        json.dump(summary, f, indent=2)
    md = markdown(manifest, replicates, agg, mismatches)
    with open(os.path.join(out_dir, "summary.md"), "w", encoding="utf-8") as f:
        f.write(md)
    if not args.quiet:
        print(md)
    incomplete = agg["missing"] or agg["damaged"]
    if incomplete:
        print(f"INCOMPLETE: {len(agg['missing'])} missing, {len(agg['damaged'])} damaged of "
              f"{requested} requested.", file=sys.stderr)
    return 1 if incomplete else 0


if __name__ == "__main__":
    sys.exit(main())
