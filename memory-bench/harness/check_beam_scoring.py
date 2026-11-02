#!/usr/bin/env python3
"""Scoring parity for BEAM (W1.11, #82): the ported aggregate functions reproduce the metrics the
mem0 suite committed beside its own per-question evaluations, to the digit, for the 1M and 10M
artefacts (their JSON is read, nothing of theirs is executed); Kendall tau-b and the nugget clamp on
fixtures against the thresholds read in the clone's source.

    python3 check_beam_scoring.py [--clone <memory-benchmarks clone>]
"""

import argparse
import json
import os
import sys

import beam_scoring as bs

DEFAULT_CLONE = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "..", "memory-research", "reference_repos", "memory-benchmarks")


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--clone", default=DEFAULT_CLONE)
    args = ap.parse_args()
    checked = 0
    for name in ("beam_1m_results.json", "beam_10m_results.json"):
        path = os.path.join(args.clone, "results", "platform", name)
        if not os.path.exists(path):
            print(f"  {name}: absent, skipped")
            continue
        d = json.load(open(path, encoding="utf-8"))
        for cutoff, committed in d["metrics_by_cutoff"].items():
            ours = bs.compute_overall_metrics(d["evaluations"], "question_type", cutoffs=[cutoff])
            c, o = committed["overall"], ours["overall"]
            for k in ("total", "correct", "errors"):
                assert c[k] == o[k], (name, cutoff, k, c[k], o[k])
            assert abs(c["accuracy"] - o["accuracy"]) < 1e-9 and abs(c["avg_score"] - o["avg_score"]) < 1e-9, (name, cutoff, c, o)
            for t, cg in committed["by_question_type"].items():
                og = ours["by_group"][t]
                assert cg["total"] == og["total"] and cg["correct"] == og["correct"], (name, t, cg, og)
                assert abs(cg["accuracy"] - og["accuracy"]) < 1e-9 and abs(cg["avg_score"] - og["avg_score"]) < 1e-9, (name, t, cg, og)
            checked += 1
            print(f"  {name} @ {cutoff}: overall {o['correct']}/{o['total']} = {o['accuracy']:.4f} %, avg {o['avg_score']:.6f}; {len(ours['by_group'])} types: identical to the committed metrics")
    assert bs.compute_kendall_tau_b([0, 1, 2, 3], [0, 1, 2, 3]) == 1.0
    assert bs.compute_kendall_tau_b([3, 2, 1, 0], [0, 1, 2, 3]) == -1.0
    assert abs(bs.compute_kendall_tau_b([0, 2, 1, 3], [0, 1, 2, 3]) - (5 - 1) / 6) < 1e-9
    assert bs.compute_kendall_tau_b([5, 0, 1], [0, 1, 2]) == 1.0, "only common items count"
    assert bs.compute_kendall_tau_b([0], [0, 1]) == 0.0
    for raw, want in ((0.0, 0.0), (0.1, 0.0), (0.24, 0.0), (0.25, 0.5), (0.3, 0.5), (0.5, 0.5), (0.74, 0.5), (0.75, 1.0), (0.9, 1.0), (1.0, 1.0), (1.4, 1.0)):
        assert bs.clamp_nugget_score(raw) == want, (raw, want)
    print(f"check_beam_scoring: ok ({checked} committed metric tables reproduced)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
