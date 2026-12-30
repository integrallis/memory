#!/usr/bin/env python3
"""Fail closed on incomplete local instrumentation observations; no quality claims."""
import argparse
import hashlib
import json
import math
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parents[1] / "memory-bench/vps"))
from summarize_replicates import cost_aggregate, cost_fields


def require(condition, message):
    if not condition:
        raise ValueError(message)


def number(value):
    return isinstance(value, (int, float)) and not isinstance(value, bool) and math.isfinite(value)


def validate_result(result):
    rows = result.get("rows", result.get("individual_results", []))
    require(len(rows) == 3, "expected all three selected questions")
    require(result.get("question_failures") == 0, "failed or unreported questions")
    require(all(not row.get("failed") and not row.get("store_failures") for row in rows), "failed row")
    require(all(number(row.get("reader_tokens_in")) and row["reader_tokens_in"] > 0
                and number(row.get("search_ms")) and row["search_ms"] >= 0 for row in rows), "missing row measurements")
    cost = result.get("cost", {})
    require(cost.get("execution_version") == 3 and cost.get("unfilled") == [], "incomplete cost accounting")
    require(cost.get("excused") == {}, "this live cell cannot excuse measurements")
    require(cost.get("hosted_calls") == {}, "hosted calls in local-only cell")
    providers = cost.get("providers_by_role", {})
    require(providers and set(providers.values()) == {"local"}, "non-local execution")
    preflight = cost.get("preflight_calls_by_role", {})
    probed = "judge" in providers or result.get("config", {}).get("judge_mode") == "f1"
    expected_probes = {role: (1 if probed and role in ("reader", "judge") else 0) for role in providers}
    require(preflight == expected_probes, "missing preflight observations")
    require(cost.get("local_calls") and all(number(v) and v > 0 for v in cost["local_calls"].values()), "missing local call counts")
    require(sum(cost["local_calls"].values()) == sum(cost.get("local_calls_by_role", {}).values()), "role/model count mismatch")
    for role, count in cost.get("local_calls_by_role", {}).items():
        require(cost.get("tokens_by_role", {}).get(role, {}).get("calls") == count, "usage/call mismatch")
        require(cost.get("hosted_calls_by_role", {}).get(role) == 0, "hosted role calls")
    require(cost.get("local_calls_by_role", {}).get("reader") == 3 + cost.get("preflight_calls_by_role", {}).get("reader", 0), "reader did not account for questions and probes")
    require(all(result.get(key, 0) == 0 for key in ("openai_retries", "judge_retries")), "retries leave transport cost uncertain")
    require(cost.get("reader_tokens_in_n") == 3, "missing reader budgets")
    require(cost.get("store_rejections") == 0, "ingestion rejected source data")
    require(number(cost.get("ingest_wall_s")) and cost["ingest_wall_s"] > 0, "missing ingest wall time")
    require(number(cost.get("ingest_turns")) and cost["ingest_turns"] > 0, "missing ingest count")
    require(cost.get("search_ms", {}).get("n") == 3, "missing searches")
    require(cost.get("server_calls") == {"factsCalls": "0", "rerankCalls": "0", "summarizerCalls": "0"}, "server stages were not disabled")
    fields = cost_fields(cost, result)
    require(all(number(value) for value in fields.values()), "summary columns remain unmeasured")
    return fields


def summarize(raw):
    cells = []
    for dataset in ("longmemeval", "locomo", "memoryagentbench"):
        for replicate in range(1, 4):
            cell = raw / f"{dataset}-r{replicate}"
            status = json.loads((cell / "status.json").read_text())
            require(status.get("status") == "pass", "failed cell " + cell.name)
            finals = list((cell / "results").glob("results_*.json"))
            require(len(finals) == 1, "missing or ambiguous final result")
            require(hashlib.sha256(finals[0].read_bytes()).hexdigest() == status.get("result_sha256"), "result hash mismatch")
            fields = validate_result(json.loads(finals[0].read_text()))
            require(fields == status.get("metrics"), "stored metrics mismatch")
            cells.append({"dataset": dataset, "replicate": replicate, "status": "ok", "cost": fields})
    aggregate = {dataset: cost_aggregate([c for c in cells if c["dataset"] == dataset])
                 for dataset in ("longmemeval", "locomo", "memoryagentbench")}
    return {"decision": "PASS", "meaning": "cost instrumentation only; no quality or performance qualification",
            "cells": cells, "aggregate": aggregate}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--raw", type=Path, default=HERE / "raw")
    args = parser.parse_args()
    report = summarize(args.raw)
    (HERE / "decision.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    lines = ["# Local cost instrumentation", "", report["meaning"], "",
             "Three fresh replicates per dataset; three questions each. Busy local host.", "",
             "| Dataset | Reader tokens | Search p50 ms | Search p95 ms | Ingest seconds | Hosted calls | Local calls |",
             "|---|---:|---:|---:|---:|---:|---:|"]
    for dataset, values in report["aggregate"].items():
        keys = ("reader_tokens_in_mean", "search_ms_p50", "search_ms_p95", "ingest_wall_s",
                "hosted_calls_total", "local_calls_total")
        lines.append("| " + dataset + " | " + " | ".join(str(values[k]) for k in keys) + " |")
    (HERE / "SUMMARY.md").write_text("\n".join(lines) + "\n")


if __name__ == "__main__":
    main()
