#!/usr/bin/env python3
"""Self-check for arena.py (#76): pairing is by shared id, the shown order is seeded (reproducible
and not constant), every pair carries its seed, and the tally reveals the order correctly."""

import sys

import arena


def main():
    a = [{"id": f"t{i}", "text": f"A{i}"} for i in range(40)] + [{"id": "only-a", "text": "x"}]
    b = [{"id": f"t{i}", "text": f"B{i}"} for i in range(40)] + [{"id": "only-b", "text": "y"}]
    pairs = arena.pair(a, b, seed=7)
    assert sorted(p["id"] for p in pairs) == sorted(f"t{i}" for i in range(40)), "pairs are exactly the shared ids"
    assert [p["id"] for p in pairs] == sorted(p["id"] for p in pairs), "in a deterministic (sorted) order"
    assert all(p["seed"] == 7 for p in pairs)
    assert pairs == arena.pair(a, b, seed=7), "the same seed gives the same order"
    firsts = [p["shown_1"]["variant"] for p in pairs]
    assert 5 < firsts.count("A") < 35, f"the shown order must vary across pairs, got A first {firsts.count('A')}/40"
    assert firsts != [p["shown_1"]["variant"] for p in arena.pair(a, b, seed=8)], "a different seed gives a different order"
    for p in pairs:
        assert {p["shown_1"]["variant"], p["shown_2"]["variant"]} == {"A", "B"}
        assert p["shown_1"]["text"].startswith(p["shown_1"]["variant"]), "the text shown is the variant's own"
    # tally: choose "1" everywhere -> wins go to whichever variant was shown first, and ties count
    choices = [{**p, "choice": "1"} for p in pairs[:-1]] + [{**pairs[-1], "choice": "tie"}]
    t = arena.tally(choices)
    assert t.get("tie") == 1 and t.get("A", 0) + t.get("B", 0) == 39
    assert t.get("A", 0) == firsts[:-1].count("A")
    try:
        arena.tally([{"id": "z", "choice": "1", "shown_1": {"variant": "A"}, "shown_2": {"variant": "B"}}])
        raise AssertionError("a choice without a seed must be refused")
    except SystemExit:
        pass
    print("check_arena: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
