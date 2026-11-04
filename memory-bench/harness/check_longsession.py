#!/usr/bin/env python3
"""Self-check for run_longsession.py (W1.5, #10): turns are replayed in session-date order with the
evidence positions found, the distance bins partition the range, the history blocks render in the
benchmark's block format, and the metrics bin by distance and count compactions. No server, no model.

    python3 check_longsession.py
"""

import sys

import run_longsession as ls


def main():
    entry = {
        "haystack_session_ids": ["a", "b", "c"],
        "haystack_dates": ["2023/05/20 (Sat) 10:00", "2023/05/10 (Wed) 10:00", "2023/05/15 (Mon) 10:00"],
        "haystack_sessions": [
            [{"role": "user", "content": "a0"}, {"role": "assistant", "content": "a1", "has_answer": True}],
            [{"role": "user", "content": "b0", "has_answer": True}, {"role": "assistant", "content": "b1"}],
            [{"role": "user", "content": "c0"}, {"role": "assistant", "content": "c1"}],
        ],
    }
    turns, evidence = ls.turns_of(entry)
    assert [t["content"] for t in turns] == ["b0", "b1", "c0", "c1", "a0", "a1"], "session-date order"
    assert evidence == [0, 5], evidence
    assert ls.bin_of(0) == "0-50" and ls.bin_of(50) == "0-50" and ls.bin_of(51) == "51-100" and ls.bin_of(401) == "401-inf"
    assert all(ls.bin_of(d) != "?" for d in range(0, 2000))
    text = ls.history_blocks([("working memory summary", [{"role": "system", "content": "S"}]),
                              ("2023/05/10 (Wed) 10:00", [{"role": "user", "content": "b0"}])], "json")
    assert "S" in text and "b0" in text and text.count("Session") >= 2, text[:200]
    rows = [
        {"question_type": "multi-session", "label": True, "distance_bin": "0-50", "compactions": 0, "records_promoted": 0, "turns_replayed": 10, "history_tokens": 100},
        {"question_type": "multi-session", "label": False, "distance_bin": "401-inf", "compactions": 3, "records_promoted": 120, "turns_replayed": 500, "history_tokens": 9000},
        {"question_type": "knowledge-update", "label": True, "distance_bin": "401-inf", "compactions": 2, "records_promoted": 90, "turns_replayed": 400, "history_tokens": 8000},
        {"question_type": "knowledge-update", "label": None, "distance_bin": "none", "turns_replayed": 1, "history_tokens": 1},
    ]
    m = ls.metrics(rows)
    assert m["n"] == 3 and abs(m["overall"] - 2 / 3) < 1e-9
    assert m["by_distance"]["401-inf"] == {"accuracy": 0.5, "n": 2} and m["by_distance"]["0-50"]["n"] == 1
    assert list(m["by_distance"]) == ["0-50", "401-inf"], "bins ordered by distance"
    unbinned = ls.metrics(rows[:1] + [dict(rows[1], distance_bin="none")])
    assert list(unbinned["by_distance"]) == ["0-50", "none"], "a judged question with no evidence turn sorts last, never crashes"
    assert m["compactions_total"] == 5 and m["questions_with_compaction"] == 2 and m["records_promoted_total"] == 210
    print("check_longsession: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
