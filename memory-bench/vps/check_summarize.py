#!/usr/bin/env python3
"""Self-check for the cost and latency columns in summarize_replicates.py (W1.8, #79): the flattened
fields, their aggregation over replicates, "n/a" where a result predates them, and the budget-matched
warning firing at 10 % and staying silent at 3 %. No files, no model.

    python3 check_summarize.py
"""

import sys

import summarize_replicates as sr


def main():
    cost = {"reader_tokens_in_mean": 25502.4, "search_ms": {"p50": 41.0, "p95": 97.5, "n": 500, "mean": 48.2},
            "hosted_calls": {"gpt-4o-mini-2024-07-18": 500, "gpt-4o-2024-08-06": 500}, "ingest_wall_s": 1812.3,
            "store_rejections": 0}
    f = sr.cost_fields(cost)
    assert f == {"reader_tokens_in_mean": 25502.4, "search_ms_p50": 41.0, "search_ms_p95": 97.5,
                 "hosted_calls_total": 1000, "ingest_wall_s": 1812.3, "store_rejections": 0}, f
    assert sr.cost_fields(None) == {k: "n/a" for k in sr.COST_KEYS}, "a result without the block is n/a, never a guess"
    assert sr.cost_fields({"search_ms": {}})["search_ms_p50"] == "n/a"

    # #79: a pre-fix block (no `unfilled` list) left ingest_wall_s null beside a filled ingest record;
    # the summary reads the record, except for a resumed pre-fix run, whose totals cover one half
    pre_fix = dict(cost, ingest_wall_s=None)
    assert sr.cost_fields(pre_fix, {"ingest": {"seconds": 10521.9}})["ingest_wall_s"] == 10521.9
    resumed = sr.cost_fields(pre_fix, {"ingest": {"seconds": 764.5}, "resumed_from": {"rows": 400}})
    assert resumed["ingest_wall_s"] == "n/a" and resumed["hosted_calls_total"] == "n/a", resumed
    fixed = dict(cost, ingest_wall_s=None, unfilled=["ingest_wall_s"])
    assert sr.cost_fields(fixed, {"ingest": {"seconds": 5.0}})["ingest_wall_s"] == "n/a", \
        "a post-fix block that says it is unfilled stays unfilled; the record is not consulted"
    assert sr.cost_fields(dict(cost, unfilled=[]), {"resumed_from": {"rows": 1}})["hosted_calls_total"] == 1000, \
        "a post-fix resumed block already counts both halves"

    reps = [{"status": "ok", "cost": {"reader_tokens_in_mean": 100.0, "search_ms_p50": 10, "search_ms_p95": 20, "hosted_calls_total": 1000, "ingest_wall_s": 50, "store_rejections": 0}},
            {"status": "ok", "cost": {"reader_tokens_in_mean": 120.0, "search_ms_p50": 30, "search_ms_p95": 60, "hosted_calls_total": 1000, "ingest_wall_s": 70, "store_rejections": 2}},
            {"status": "missing"}]
    agg = sr.cost_aggregate(reps)
    assert agg["reader_tokens_in_mean"] == 110.0 and agg["search_ms_p50"] == 20.0 and agg["search_ms_p95"] == 40.0, agg
    assert agg["store_rejections"] == 1.0 and agg["ingest_wall_s"] == 60.0
    mixed = sr.cost_aggregate(reps[:1] + [{"status": "ok", "cost": sr.cost_fields(None)}])
    assert mixed["reader_tokens_in_mean"] == "n/a", "one replicate without the column makes the mean n/a"

    a = {"cost": {"reader_tokens_in_mean": 25502.0}}
    assert sr.budget_warning(a, {"cost": {"reader_tokens_in_mean": 25952.0}}, "k10").startswith("budget-matched"), "1.7 % apart"
    assert sr.budget_warning(a, {"cost": {"reader_tokens_in_mean": 24700.0}}, "x").startswith("budget-matched"), "3.1 % apart"
    assert sr.budget_warning(a, {"cost": {"reader_tokens_in_mean": 22950.0}}, "k5").startswith("WARNING"), "10 % apart"
    assert sr.budget_warning(a, {"cost": {"reader_tokens_in_mean": "n/a"}}, "old").startswith("budget: cannot compare")
    # #78: an oracle-split result is never averaged with an S result
    try:
        sr.aggregate([{"status": "ok", "split": "s", "score": 68.0, "secondary": 68.0, "secondary_metric": "task-avg", "metric": "judged acc", "per_sample": {}, "questions": 500},
                      {"status": "ok", "split": "oracle", "score": 90.0, "secondary": 90.0, "secondary_metric": "task-avg", "metric": "judged acc", "per_sample": {}, "questions": 500}], 2)
        raise AssertionError("mixed splits must be refused")
    except SystemExit as e:
        assert "different splits" in str(e)
    # #318: a result judged off the benchmark's hosted pin is a protocol deviation, never pooled with the pin
    pinned = {"judge_protocol": {"pinned": "gpt-4o-2024-08-06", "matches": True}}
    local = {"judge_protocol": {"pinned": "gpt-4o-2024-08-06", "matches": False},
             "models": {"judge_model": {"configured": "local:qwen3-1.7b", "id": "qwen3-1.7b", "route": "local"}}}
    assert not sr.judge_deviation(pinned) and sr.judge_deviation(local)
    assert not sr.judge_deviation({}), "a result without the record (pre-#318, or unjudged) is not a deviation"
    assert sr.judge_configured(local) == "local:qwen3-1.7b"

    def judged(label, score, deviation):
        return {"label": label, "status": "ok", "split": "s", "score": score, "secondary": score,
                "metric": "judged acc", "secondary_metric": "task-avg", "per_sample": {}, "questions": 500,
                "judge_deviation": deviation, "judge_configured": "local:qwen3-1.7b" if deviation else "openai:gpt-4o-2024-08-06",
                "judge_protocol": {"pinned": "gpt-4o-2024-08-06", "matches": not deviation}}
    try:
        sr.aggregate([judged("r1", 68.0, False), judged("r2-local", 71.0, True)], 2)
        raise AssertionError("a deviating replicate must never be pooled with protocol replicates")
    except SystemExit as e:
        assert "would be pooled" in str(e) and "r2-local" in str(e), str(e)
    both = sr.aggregate([judged("r1", 70.0, True), judged("r2", 72.0, True)], 2)
    assert both["judge_deviation"] and both["score_mean"] == 71.0, both
    assert not sr.aggregate([judged("r1", 70.0, False)], 1)["judge_deviation"]
    # a damaged deviating replicate is kept out of the mean, so it does not pool either
    damaged = dict(judged("r2", 10.0, True), status="damaged")
    assert sr.aggregate([judged("r1", 70.0, False), damaged], 2)["score_mean"] == 70.0
    row = dict(judged("r1", 70.0, True), box_type="ccx33", jar_sha256="", commit="", reader_model="local:qwen3-1.7b")
    md = sr.markdown({"arm": "lme-local-judge", "competency": "LongMemEval-S"}, [row],
                     sr.aggregate([judged("r1", 70.0, True)], 1), [])
    assert "PROTOCOL DEVIATION" in md and "local:qwen3-1.7b" in md, md
    print("check_summarize: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
