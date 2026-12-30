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
import re
import statistics
import sys


# The repository root: this file lives at memory-bench/vps/.
REPO_ROOT = os.path.realpath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))


def repo_relative(path):
    """A path inside the repository is recorded relative to its root, never as the absolute path of
    whichever checkout ran the summary: a summary regenerated on another machine is then byte-equal
    and carries no local directory. A path outside the repository is recorded as given."""
    real = os.path.realpath(path)
    if real == REPO_ROOT or real.startswith(REPO_ROOT + os.sep):
        return os.path.relpath(real, REPO_ROOT)
    return path

# Two-sided 95% Student t critical values by degrees of freedom; 1.960 beyond the table.
T95 = {1: 12.706, 2: 4.303, 3: 3.182, 4: 2.776, 5: 2.571, 6: 2.447, 7: 2.365, 8: 2.306,
       9: 2.262, 10: 2.228, 11: 2.201, 12: 2.179, 13: 2.160, 14: 2.145, 15: 2.131, 16: 2.120,
       17: 2.110, 18: 2.101, 19: 2.093, 20: 2.086, 21: 2.080, 22: 2.074, 23: 2.069, 24: 2.064,
       25: 2.060, 26: 2.056, 27: 2.052, 28: 2.048, 29: 2.045, 30: 2.042}


def t95(df):
    return T95.get(df, 1.960) if df >= 1 else None


# Harness flags that name a model, and the provider prefixes an arm names one with (#255;
# memory-bench/harness/model_ids.py resolves them).
MODEL_KEYS = {"model", "judge_model", "hippo_llm", "hippo_embed", "judge"}
PROVIDER_PREFIXES = ("openai:", "local:")
COST_KEYS = ("reader_tokens_in_mean", "search_ms_p50", "search_ms_p95", "hosted_calls_total", "ingest_wall_s", "store_rejections")


def cost_fields(cost, result=None):
    """The cost block flattened to the columns the tables print; a missing block or field is "n/a".

    A block written before #79's fix (it has no `unfilled` list) left `ingest_wall_s` null although
    the same result's `ingest` record holds the measurement: the runner computed the block before it
    assigned the record. That value is read from the record -- unless the run was resumed, because
    the pre-fix runner restarted both its ingestion totals and its call counters on resume, so a
    resumed pre-fix result's ingest and hosted calls cover the second process only and are "n/a"."""
    if not cost:
        return {k: "n/a" for k in COST_KEYS}
    cost = dict(cost)
    result = result or {}
    pre_fix = "unfilled" not in cost
    if pre_fix and result.get("resumed_from"):
        cost["ingest_wall_s"] = None
        cost["hosted_calls"] = None
    elif pre_fix and cost.get("ingest_wall_s") is None:
        cost["ingest_wall_s"] = (result.get("ingest") or {}).get("seconds")
    search = cost.get("search_ms") or {}
    calls = cost.get("hosted_calls") or {}
    measured_calls = cost.get("execution_version") in (2, 3)
    out = {
        "reader_tokens_in_mean": cost.get("reader_tokens_in_mean", "n/a") if cost.get("reader_tokens_in_mean") is not None else "n/a",
        "search_ms_p50": search.get("p50") if search.get("p50") is not None else "n/a",
        "search_ms_p95": search.get("p95") if search.get("p95") is not None else "n/a",
        "hosted_calls_total": sum(calls.values()) if calls or (measured_calls and isinstance(cost.get("hosted_calls"), dict)) else "n/a",
        "ingest_wall_s": cost.get("ingest_wall_s") if cost.get("ingest_wall_s") is not None else "n/a",
        "store_rejections": cost.get("store_rejections") if cost.get("store_rejections") is not None else "n/a",
    }

    if measured_calls:
        local = cost.get("local_calls")
        out["local_calls_total"] = sum(local.values()) if isinstance(local, dict) else "n/a"
    return out


def cost_aggregate(replicates):
    """Means of the numeric cost columns over the ok replicates; "n/a" where any replicate lacks one."""
    ok = [r for r in replicates if r.get("status") == "ok"]
    out = {}
    keys = COST_KEYS + (("local_calls_total",) if any("local_calls_total" in r.get("cost", {}) for r in ok) else ())
    for key in keys:
        values = [r.get("cost", {}).get(key) for r in ok]
        if ok and all(isinstance(v, (int, float)) for v in values):
            out[key] = round(statistics.mean(values), 1)
        else:
            out[key] = "n/a"
    return out


def budget_warning(agg, other_agg, other_name, tolerance=0.05):
    """Two arms named as budget-matched must read within `tolerance` of each other's mean reader
    tokens; otherwise the comparison is not budget-matched and the summary says so."""
    a, b = agg.get("cost", {}).get("reader_tokens_in_mean"), other_agg.get("cost", {}).get("reader_tokens_in_mean")
    if not isinstance(a, (int, float)) or not isinstance(b, (int, float)) or max(a, b) == 0:
        return f"budget: cannot compare with {other_name} (reader tokens n/a on one side)"
    diff = abs(a - b) / max(a, b)
    if diff > tolerance:
        return f"WARNING: not budget-matched with {other_name}: mean reader tokens {a:.0f} vs {b:.0f} ({100 * diff:.1f} % apart, tolerance {100 * tolerance:.0f} %)"
    return f"budget-matched with {other_name}: mean reader tokens {a:.0f} vs {b:.0f} ({100 * diff:.1f} % apart)"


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


def judge_deviation(result):
    """Whether a result was judged by a model other than its benchmark's hosted pin. The runners record
    ``judge_protocol`` = ``{"pinned": ..., "matches": ...}`` since #318 (``model_ids.protocol_pin``): a
    local judge, or a hosted one that is not the pin, is a protocol deviation and its number is never
    comparable with a published-protocol score. A result without the record (unjudged, or written
    before #318, when only the hosted endpoint was reachable) is not marked as a deviation."""
    record = result.get("judge_protocol") if isinstance(result, dict) else None
    return isinstance(record, dict) and record.get("matches") is False


def judge_configured(result):
    """The judge as the run named it (``local:<id>`` or ``openai:<id>``), from its ``models`` block."""
    models = result.get("models") or {}
    for dest in ("judge_model", "judge"):
        if isinstance(models.get(dest), dict) and models[dest].get("configured"):
            return models[dest]["configured"]
    return result.get("judge_model")


def is_deviation(row):
    """A replicate (``judge_deviation``) or a rendered cell (``deviation``) that deviates (#318)."""
    return bool(row.get("judge_deviation", row.get("deviation")))


def split_of(row):
    """The LongMemEval split a replicate or rendered cell records (``s``, ``m`` or ``oracle``), or None
    for a row of another benchmark. A LongMemEval cell with no split label is a LongMemEval-S run from
    before #78 (review 2026-12-06: every LongMemEval-S cell on the evidence page is one), so it counts
    as ``s`` -- or as ``m`` when its benchmark names LongMemEval-M -- never as "no split", which let the
    guard accept S rows beside the oracle control."""
    if row.get("split"):
        return row["split"]
    competency = str(row.get("competency") or "")
    if competency.startswith("LongMemEval"):
        return "m" if competency.upper().endswith("-M") else "s"
    return None


def require_clean_calibration(row, where):
    """Reject declared admission calibration against its source evaluation material (#618).

    Historical records without this declaration remain readable; absence is not evidence that
    calibration was independent. New tuned runs name datasets in ``calibration_datasets``.
    """
    calibration = row.get("calibration_datasets", [])
    if not isinstance(calibration, list) or any(not isinstance(x, str) or not x.strip() for x in calibration):
        raise SystemExit(f"{where}: calibration_datasets must be a list of nonempty dataset names (#618)")
    normalize = lambda value: re.sub(r"[^a-z0-9]", "", str(value).lower())
    if not any(normalize(x).startswith(("admissionv1", "admissionv2")) for x in calibration):
        return
    dataset = row.get("dataset") or {}
    names = ([dataset.get(k, "") for k in ("name", "file", "path")]
             if isinstance(dataset, dict) else [dataset])
    names.append(row.get("competency", ""))
    names = [normalize(n) for n in names]
    split = normalize(row.get("split") or (dataset.get("split") if isinstance(dataset, dict) else "") or "")
    lme = any("longmemeval" in n for n in names)
    conflict = any("conflictresolution" in n or "factconsolidation" in n for n in names)
    explicit_s = any("longmemevals" in n for n in names)
    other_split = split in ("m", "oracle") or any(
        "longmemevalm" in n or "longmemevaloracle" in n for n in names)
    if conflict or explicit_s or (lme and (split == "s" or not other_split)):
        raise SystemExit(f"{where}: admission-calibrated models or thresholds must not be reported on "
                         "MemoryAgentBench/Conflict_Resolution or LongMemEval-S (#618); "
                         "their source material overlaps")


def require_one_split(rows, where):
    """Refuses (``SystemExit``) to put rows from different LongMemEval splits in one table (#78). The
    oracle split is a control (evidence sessions only): it is reported in its own labelled table and is
    never averaged with, ranked beside or tabulated with a LongMemEval-S result. A row of another
    benchmark has no split; an unlabelled LongMemEval cell is S (:func:`split_of`)."""
    for row in rows:
        require_clean_calibration(row, where)
    splits = sorted({split_of(r) for r in rows if split_of(r)})
    if len(splits) > 1:
        names = ", ".join(f"{r.get('label') or r.get('arm') or r.get('source')} ({split_of(r)})"
                          for r in rows if split_of(r))
        raise SystemExit(f"{where}: rows come from different splits {splits} ({names}). The oracle split is a "
                         "control that is never pooled or tabulated with a LongMemEval-S result (#78); "
                         "report it in its own labelled table.")
    return rows


def require_one_protocol(rows, where):
    """Refuses (``SystemExit``) to pool rows judged under the benchmark's pin with rows that deviate
    from it (#318): they render in separate tables, labelled, and are never averaged together. One
    protocol is also one LongMemEval split (#78, :func:`require_one_split`)."""
    require_one_split(rows, where)
    if len({is_deviation(r) for r in rows}) > 1:
        names = ", ".join(str(r.get("label") or r.get("arm") or r.get("source")) for r in rows if is_deviation(r))
        raise SystemExit(f"{where}: rows judged by a model other than the benchmark's hosted pin ({names}) "
                         "would be pooled with protocol rows. A protocol deviation is reported in its own "
                         "labelled table and never averaged with published-protocol rows (#318).")
    return rows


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
    # A declaration on either the raw result or its manifest entry cannot disappear when reduced
    # to a reporting row. Do not add fields to older records: frozen summaries keep their bytes.
    for record in (result, entry):
        if "calibration_datasets" in record:
            require_clean_calibration(dict(result, calibration_datasets=record["calibration_datasets"]), path)
    config = result.get("config") or {}
    server = result.get("server_config") or {}
    after = result.get("server_config_after") or {}
    failures = result.get("question_failures", 0) or 0
    if result.get("judged"):
        # A judged arm (run_longmemeval.py): the headline is judged accuracy, the secondary is the
        # benchmark's task-averaged accuracy, and the per-column table is per question type.
        j = result["judged"]
        score, secondary = 100.0 * j["overall"], 100.0 * j["task_averaged"]
        metric, secondary_metric = "judged acc", "task-avg"
        samples = collections.OrderedDict((t, round(100.0 * a, 2)) for t, a in j["per_type"].items())
        if j.get("abstention") is not None:
            samples["abstention"] = round(100.0 * j["abstention"], 2)
        questions = j["n"]
        extra = {"arm": result.get("arm"), "judge_model": result.get("judge_model"),
                 "judge_models_resolved": result.get("judge_models_resolved"),
                 "ingest_turns_per_second": (result.get("ingest") or {}).get("turns_per_second")}
    else:
        score, secondary = 100.0 * result["final_subem"], 100.0 * result["final_f1"]
        metric, secondary_metric = "SubEM", "F1"
        samples, _ = per_sample(result)
        questions = result.get("num_evaluated", len(result.get("individual_results", [])))
        extra = {}
    out.update({
        "status": "damaged" if failures else "ok",
        "results_file": os.path.relpath(path, base),
        "run_tag": result.get("run_tag"),
        "timestamp": result.get("timestamp"),
        "metric": metric, "secondary_metric": secondary_metric,
        "score": round(score, 2), "secondary": round(secondary, 2),
        "questions": questions,
        "question_failures": failures,
        **extra,
        "openai_retries": result.get("openai_retries", 0),
        "prompt": config.get("prompt"),
        # the split (LongMemEval s or oracle); a control split is never averaged with a headline split (#78)
        "split": (result.get("split") or ((result.get("dataset") or {}).get("split"))) if isinstance(result, dict) else None,
        # which data the replicate measured; a result that cannot say is summarised as "(not recorded)"
        "dataset_revision": ((result.get("dataset") or {}).get("revision") if isinstance(result, dict) else None),
        "reader_model": config.get("model"),
        "reader_models_resolved": result.get("reader_models_resolved"),
        # the judge against the benchmark's hosted pin (#318); a deviation is never pooled with the pin
        "judge_protocol": result.get("judge_protocol"),
        "judge_deviation": judge_deviation(result),
        "judge_configured": judge_configured(result),
        # the cost and latency columns (W1.8, #79): measured by the harness, "n/a" when the result
        # predates them -- never estimated from anything else
        "cost": cost_fields(result.get("cost"), result),
        "server": {k: server.get(k, "") for k in ("build", "retrieval", "index", "embedder", "facts",
                                                   "factsModel", "supersede")},
        "server_after": {k: after.get(k, "") for k in ("factsModelResolved", "factsResponseMismatches",
                                                        "factsCallFailures")} if after else None,
        "per_sample": samples,
    })
    if failures:
        out["reason"] = f"{failures} failed question(s); kept out of the mean"
    if "calibration_datasets" in result or "calibration_datasets" in entry:
        out.update(calibration_datasets=sorted(set(result.get("calibration_datasets", [])
                                                   + entry.get("calibration_datasets", []))),
                   competency=result.get("competency"), dataset=result.get("dataset"))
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
            if key in MODEL_KEYS and isinstance(value, str):
                # an arm names a model with its provider prefix (#255); the run records the id the
                # endpoint was asked for, and its route under "models"
                value = value.split(":", 1)[1] if value.startswith(PROVIDER_PREFIXES) else value
            if str(actual) != str(value):
                found.append(f"{rep['label']}: {key} arm={value!r} run={actual!r}")
        want_require = sorted(f"{k}={v}" for k, v in (arm.get("require") or {}).items())
        have_require = sorted(config.get("require") or [])
        if want_require != have_require:
            found.append(f"{rep['label']}: require arm={want_require} run={have_require}")
    return found


def aggregate(replicates, requested):
    # one protocol is one judge pin (#318) and one LongMemEval split (#78)
    ok = require_one_protocol([r for r in replicates if r["status"] == "ok"], "aggregate")
    scores = [r["score"] for r in ok]
    secondaries = [r["secondary"] for r in ok]
    cost = cost_aggregate(replicates)
    n = len(scores)
    agg = {"requested": requested, "completed": n,
           "judge_deviation": any(is_deviation(r) for r in ok),
           "metric": ok[0]["metric"] if ok else None,
           "secondary_metric": ok[0]["secondary_metric"] if ok else None,
           "cost": cost,
           "missing": [r["label"] for r in replicates if r["status"] == "missing"],
           "damaged": [r["label"] for r in replicates if r["status"] == "damaged"]}
    if n:
        agg["score_mean"] = round(statistics.mean(scores), 2)
        agg["secondary_mean"] = round(statistics.mean(secondaries), 2)
    if n >= 2:
        sd = statistics.stdev(scores)
        half = t95(n - 1) * sd / math.sqrt(n)
        agg.update({"score_sd": round(sd, 2), "secondary_sd": round(statistics.stdev(secondaries), 2),
                    "t95_df": n - 1, "t95_half_width": round(half, 2),
                    "score_ci95": [round(agg["score_mean"] - half, 2), round(agg["score_mean"] + half, 2)]})
    else:
        agg.update({"score_sd": None, "secondary_sd": None, "t95_df": None, "t95_half_width": None,
                    "score_ci95": None})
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
    metric = agg.get("metric") or "score"
    secondary = agg.get("secondary_metric") or "secondary"
    lines = [f"# {manifest.get('arm', 'arm')} — {manifest.get('competency', '')}, "
             f"{agg['completed']} of {agg['requested']} requested replicates", ""]
    if agg.get("judge_deviation"):
        devs = [r for r in replicates if r.get("judge_deviation")]
        judges = sorted({str(r.get("judge_configured")) for r in devs})
        pins = sorted({str((r.get("judge_protocol") or {}).get("pinned")) for r in devs})
        lines += [f"**PROTOCOL DEVIATION**: judged by {', '.join(judges)}, not the benchmark's pinned hosted judge "
                  f"{', '.join(pins)}. These numbers are not comparable to published-protocol scores and are "
                  "never pooled with rows judged under the pin.", ""]
    head = (f"| replicate | box | jar | commit | prompt | reader | {metric} | {secondary} | "
            + " | ".join(short) + " |")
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
        prompt = r.get("prompt") or r.get("arm") or ""
        lines.append(f"| {r['label']}{mark} | {r['box_type']} | {r['jar_sha256'][:12]} | {r['commit'][:40]} "
                     f"| {prompt} | {reader} | {r['score']:.2f} | {r['secondary']:.2f} | " + " | ".join(cells) + " |")
    if agg["completed"]:
        sd = f" ± {agg['score_sd']:.2f}" if agg["score_sd"] is not None else ""
        ci = (f", 95% t-interval [{agg['score_ci95'][0]:.2f}, {agg['score_ci95'][1]:.2f}] (df={agg['t95_df']})"
              if agg["score_ci95"] else ", no interval at n=1")
        cells = [f"{agg['per_sample_mean'][l]:.1f}" for l in labels]
        lines.append(f"| **mean{sd} (n={agg['completed']} of {agg['requested']})** | | | | | | "
                     f"**{agg['score_mean']:.2f}** | {agg['secondary_mean']:.2f} | " + " | ".join(cells) + " |")
        c = agg.get("cost") or {}
        lines += ["", "cost and latency (means over ok replicates): reader tokens in "
                  f"{c.get('reader_tokens_in_mean', 'n/a')}, search ms p50 {c.get('search_ms_p50', 'n/a')} / p95 "
                  f"{c.get('search_ms_p95', 'n/a')}, hosted calls {c.get('hosted_calls_total', 'n/a')}, ingest wall s "
                  f"{c.get('ingest_wall_s', 'n/a')}, store rejections {c.get('store_rejections', 'n/a')}"]
        if "local_calls_total" in c:
            lines[-1] += f", local calls {c['local_calls_total']}"
        lines += ["", f"{metric} mean {agg['score_mean']:.2f}{sd}{ci}; {secondary} mean {agg['secondary_mean']:.2f}"
                  + (f" ± {agg['secondary_sd']:.2f}" if agg["secondary_sd"] is not None else "") + "."]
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
    lines += ["", "Columns are the harness's sample order (or the benchmark's question types for a judged arm); "
                  "every number is read from the results files named in summary.json."]
    return "\n".join(lines) + "\n"


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--manifest", required=True, action="append",
                    help="replicates.json; repeatable, so replicates run on several boxes (one manifest "
                         "each) are summarised together. Directories resolve relative to each manifest; "
                         "`requested` is the largest value seen unless --requested is given.")
    ap.add_argument("--arm", help="arm.json to check the recorded configuration against")
    ap.add_argument("--requested", type=int, help="override the manifest's requested count")
    ap.add_argument("--out", help="directory for summary.json / summary.md (default: beside the manifest)")
    ap.add_argument("--quiet", action="store_true")
    ap.add_argument("--budget-matched", default=None, metavar="SUMMARY_JSON",
                    help="another arm's summary.json this arm is compared with as budget-matched; warns when "
                         "the mean reader tokens differ by more than 5 %% (W1.8)")
    args = ap.parse_args()

    global base_dir
    manifests = [json.load(open(m, encoding="utf-8")) for m in args.manifest]
    manifest = manifests[0]
    base_dir = os.path.dirname(os.path.abspath(args.manifest[0]))
    requested = args.requested or max(m.get("requested") or len(m["replicates"]) for m in manifests)
    replicates = []
    for path, m in zip(args.manifest, manifests):
        here = os.path.dirname(os.path.abspath(path))
        for e in m["replicates"]:
            rep = summarise_replicate(e, here)
            if rep.get("results_file"):
                rep["results_file"] = os.path.relpath(os.path.join(here, rep["results_file"]), base_dir)
            replicates.append(rep)
    replicates.sort(key=lambda r: r["label"])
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
    budget_check = None
    if args.budget_matched:
        other = json.load(open(args.budget_matched, encoding="utf-8"))
        budget_check = budget_warning(agg, other.get("aggregate") or {}, os.path.basename(os.path.dirname(os.path.abspath(args.budget_matched))) or args.budget_matched)
        print(budget_check)
    out_dir = args.out or base_dir
    os.makedirs(out_dir, exist_ok=True)
    summary = {"manifest": [os.path.relpath(m, out_dir) for m in args.manifest], "arm": manifest.get("arm"),
               "arm_file": repo_relative(args.arm) if args.arm else None, "competency": manifest.get("competency"),
               "aggregate": agg, "replicates": replicates, "arm_mismatches": mismatches,
               "budget_check": budget_check}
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
