#!/usr/bin/env python3
"""BEAM's aggregate scoring, ported from mem0ai/memory-benchmarks `benchmarks/common/metrics.py` and
`benchmarks/beam/run.py` (`_clamp_nugget_score`) at commit 4b61c5d (Apache License 2.0, Copyright
mem0ai; the upstream files and their digests are named in beam_protocol.json). Ported by reading, in
the same logic, so a result scored here and a result the suite committed are scored the same way;
check_beam_scoring.py proves it on the suite's committed artefacts.
"""

import statistics
from collections import defaultdict


def compute_group_metrics(evaluations, group_key, cutoff_label=None, pass_threshold=0.5):
    groups = defaultdict(list)
    for e in evaluations:
        group = e.get(group_key, "unknown")
        if cutoff_label:
            cr = e.get("cutoff_results", {}).get(cutoff_label, {})
            score = cr.get("score", 0.0)
        else:
            score = e.get("score", 0.0)
        groups[group].append(score)
    result = {}
    for name in sorted(groups):
        scores = groups[name]
        correct = sum(1 for s in scores if s >= pass_threshold)
        result[name] = {"group_name": name, "total": len(scores), "correct": correct,
                        "accuracy": correct / len(scores) * 100 if scores else 0.0,
                        "avg_score": statistics.mean(scores) if scores else 0.0}
    return result


def compute_overall_metrics(evaluations, group_key, cutoffs=None, pass_threshold=0.5):
    if not evaluations:
        return {}
    primary_cutoff = cutoffs[-1] if cutoffs else None
    all_scores = []
    error_count = 0
    for e in evaluations:
        if primary_cutoff:
            cr = e.get("cutoff_results", {}).get(primary_cutoff, {})
            all_scores.append(cr.get("score", 0.0))
            if cr.get("judgment") == "ERROR" or cr.get("error"):
                error_count += 1
        else:
            all_scores.append(e.get("score", 0.0))
            if e.get("judgment") == "ERROR":
                error_count += 1
    correct = sum(1 for s in all_scores if s >= pass_threshold)
    total = len(all_scores)
    return {
        "overall": {"total": total, "correct": correct, "errors": error_count,
                    "accuracy": correct / total * 100 if total else 0.0,
                    "avg_score": statistics.mean(all_scores) if all_scores else 0.0},
        "by_group": compute_group_metrics(evaluations, group_key, primary_cutoff, pass_threshold),
    }


def compute_kendall_tau_b(predicted_order, reference_order):
    if len(predicted_order) < 2 or len(reference_order) < 2:
        return 0.0
    pred_rank = {v: i for i, v in enumerate(predicted_order)}
    ref_rank = {v: i for i, v in enumerate(reference_order)}
    items = sorted(set(predicted_order) & set(reference_order))
    if len(items) < 2:
        return 0.0
    concordant = discordant = tied_pred = tied_ref = 0
    for i in range(len(items)):
        for j in range(i + 1, len(items)):
            a, b = items[i], items[j]
            pred_diff = pred_rank[a] - pred_rank[b]
            ref_diff = ref_rank[a] - ref_rank[b]
            if pred_diff == 0 and ref_diff == 0:
                tied_pred += 1
                tied_ref += 1
            elif pred_diff == 0:
                tied_pred += 1
            elif ref_diff == 0:
                tied_ref += 1
            elif (pred_diff > 0 and ref_diff > 0) or (pred_diff < 0 and ref_diff < 0):
                concordant += 1
            else:
                discordant += 1
    n1 = concordant + discordant + tied_pred
    n2 = concordant + discordant + tied_ref
    if n1 == 0 or n2 == 0:
        return 0.0
    return (concordant - discordant) / ((n1 * n2) ** 0.5)


def clamp_nugget_score(raw):
    """A judge's raw score snapped to {0, 0.5, 1}: >= 0.75 is 1, >= 0.25 is 0.5, else 0."""
    if raw >= 0.75:
        return 1.0
    if raw >= 0.25:
        return 0.5
    return 0.0
