#!/usr/bin/env python3
"""Self-check for the cutoff curve and the sufficiency metrics in run_longmemeval.py (#76), on a
synthetic entry: the plan always holds the arm's k, histories at a smaller cutoff are a prefix of the
rounds at a larger one, hit keys resolve the way the history builder does, and the per-cutoff and
sufficiency metrics add up. No model, no server.

    python3 check_cutoffs.py
"""

import json
import sys

import run_longmemeval as lme


def main():
    assert lme.cutoff_plan(50, "") == [50]
    assert lme.cutoff_plan(50, "5,10,20,50,10") == [5, 10, 20, 50], "ascending, unique, the arm's k included"
    assert lme.cutoff_plan(10, "50") == [10, 50]
    for bad in ("0", "a", "5,-1"):
        try:
            lme.cutoff_plan(50, bad); raise AssertionError(bad)
        except ValueError:
            pass

    # a synthetic question: three sessions of two rounds each, dated out of order
    entry = {
        "question_id": "q1", "question_type": "single-session-user", "question": "what?", "answer": "that",
        "question_date": "2023/05/30 (Tue) 10:00",
        "haystack_session_ids": ["s0", "s1", "s2"],
        "haystack_dates": ["2023/05/20 (Sat) 10:00", "2023/05/10 (Wed) 10:00", "2023/05/15 (Mon) 10:00"],
        "haystack_sessions": [
            [{"role": "user", "content": f"u{s}{t}", "has_answer": False}, {"role": "assistant", "content": f"a{s}{t}"}]
            + [{"role": "user", "content": f"u{s}{t + 1}"}, {"role": "assistant", "content": f"a{s}{t + 1}"}]
            for s, t in ((0, 0), (1, 0), (2, 0))
        ],
    }
    # stored ids map to (session, turn) for the user turns; one hit is foreign (unmapped)
    id_map = {"m-00": (0, 0), "m-02": (0, 2), "m-10": (1, 0), "m-20": (2, 0)}
    text_map = {("s1", "u11"): (1, 2)}
    hits = [{"id": "m-20"}, {"id": "m-00"}, {"id": "zzz", "sessionId": "s1", "text": "u11"}, {"id": "m-10"}, {"id": "nope", "text": "?"}]
    keys = lme.hit_keys(hits, id_map, text_map)
    assert keys == [[2, 0], [0, 0], [1, 2], [1, 0], None], keys
    h1, r1, *_ = lme.history_string(entry, hits, id_map, text_map, 1, "json")
    h2, r2, *_ = lme.history_string(entry, hits, id_map, text_map, 2, "json")
    h4, r4, *_ = lme.history_string(entry, hits, id_map, text_map, 4, "json")
    assert (r1, r2, r4) == (1, 2, 4), (r1, r2, r4)
    assert "u20" in h1 and "u00" not in h1
    assert "u20" in h2 and "u00" in h2 and "u11" not in h2
    assert all(x in h4 for x in ("u20", "u00", "u11", "u10")), "a larger cutoff reads a superset of rounds"
    # rounds sorted by session date (s1 05/10 < s2 05/15 < s0 05/20); within one date the sort is stable
    assert max(h4.index("u10"), h4.index("u11")) < h4.index("u20") < h4.index("u00"), "rounds sorted by session date"
    assert h4.index("u11") < h4.index("u10"), "same-date rounds keep retrieval order (stable sort)"

    # metrics at cutoffs: two rows, labels differ by cutoff
    rows = [
        {"question_type": "single-session-user", "abstention": False, "label": True, "sufficient": True,
         "by_cutoff": {"5": {"label": False}, "50": {"label": True}}},
        {"question_type": "multi-session", "abstention": False, "label": False, "sufficient": True,
         "by_cutoff": {"5": {"label": False}, "50": {"label": False}}},
        {"question_type": "multi-session", "abstention": True, "label": True, "sufficient": None,
         "by_cutoff": {"5": {"label": True}, "50": {"label": True}}},
        {"question_type": "knowledge-update", "abstention": False, "label": True, "sufficient": False, "by_cutoff": None},
    ]
    m = lme.metrics_by_cutoff(rows, [5, 50])
    assert m["5"]["n_rows"] == 3 and m["50"]["n_rows"] == 3, m
    assert abs(m["5"]["overall"] - 1 / 3) < 1e-9 and abs(m["50"]["overall"] - 2 / 3) < 1e-9, m
    assert m["5"]["abstention"] == 1.0
    suff = lme.sufficiency_metrics(rows)
    assert suff["n"] == 3 and suff["agreement"] == {"sufficient_correct": 1, "sufficient_wrong": 1, "insufficient_correct": 1}, suff
    assert abs(suff["reader_failure_rate"] - 1 / 3) < 1e-9 and suff["retrieval_failure_rate"] == 0.0
    assert suff["per_type_n"] == {"knowledge-update": 1, "multi-session": 1, "single-session-user": 1}, "abstention rows excluded"
    assert "{history}" in lme.SUFFICIENCY_PROMPT and "{answer}" in lme.SUFFICIENCY_PROMPT
    # #67: a session unit -- one memory per session, a hit reads the whole session
    assert lme.session_text(entry["haystack_sessions"][0], "user") == "u00\nu01"
    assert lme.session_text(entry["haystack_sessions"][0], "both").startswith("user: u00\nassistant: a00\n")
    sid_map = {"m-s0": (0, None), "m-s2": (2, None)}
    h, r, unmapped, *_ = lme.history_string(entry, [{"id": "m-s2"}, {"id": "m-s0"}], sid_map, {}, 5, "json")
    assert r == 2 and unmapped == 0 and all(x in h for x in ("u20", "a20", "u21", "a21", "u00", "a01")), "a session hit reads every turn of the session"
    assert h.index("u20") < h.index("u00"), "sessions sorted by date"
    assert lme.hit_keys([{"id": "m-s2"}], sid_map, {}) == [[2, None]]
    print("check_cutoffs: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
