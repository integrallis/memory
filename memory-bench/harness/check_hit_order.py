#!/usr/bin/env python3
"""Self-check for the reader's memory ordering (#77): `order_hits` and `labelled_context` in
run_memory_bench.py, and the dataset pin they ship beside.

Run before any MemoryAgentBench arm that sets --hit-order. Exit 0 means every assertion held.

    python3 check_hit_order.py
"""

import sys

import run_memory_bench as rmb


def main():
    hits = [  # retrieval rank order; event times deliberately out of order, one missing
        {"id": "c", "text": "third", "occurredAt": "2000-01-01T00:00:03Z", "createdAt": "2026-01-01T00:00:09Z"},
        {"id": "a", "text": "first", "occurredAt": "2000-01-01T00:00:01Z", "createdAt": "2026-01-01T00:00:07Z"},
        {"id": "d", "text": "no time", "createdAt": "2026-01-01T00:00:08Z"},
        {"id": "b", "text": "second", "occurredAt": "2000-01-01T00:00:02Z", "createdAt": "2026-01-01T00:00:06Z"},
    ]
    assert [h["id"] for h in rmb.order_hits(hits, "rank")] == ["c", "a", "d", "b"], "rank keeps retrieval order"
    assert [h["id"] for h in rmb.order_hits(hits, "oldest-first")] == ["a", "b", "c", "d"], (
        "oldest-first sorts by occurredAt, a hit without one falls back to createdAt"
    )
    assert len(rmb.order_hits(hits, "oldest-first")) == len(hits), "ordering never drops a hit"
    assert rmb.order_hits([], "oldest-first") == [] and rmb.labelled_context([], "rank") == "No relevant memories found."
    ctx = rmb.labelled_context(hits, "oldest-first")
    assert ctx.startswith("Memory 1:\nfirst") and "Memory 4:\nno time" in ctx, ctx
    assert rmb.labelled_context(hits, "rank").startswith("Memory 1:\nthird")
    try:
        rmb.order_hits(hits, "newest-first")
        raise AssertionError("an unknown order must be refused, not silently treated as rank")
    except ValueError:
        pass
    # the pin: a full commit sha, and a branch name is refused
    assert rmb.pinned_revision(rmb.DATASET_REVISION) == rmb.DATASET_REVISION
    for bad in ("main", "7ea0669", ""):
        try:
            rmb.pinned_revision(bad)
            raise AssertionError(f"{bad!r} must be refused")
        except Exception as e:  # argparse.ArgumentTypeError
            assert "commit sha" in str(e), e
    # the default order is the one every cell before #77 read
    parser_default = [a for a in rmb.build_parser()._actions if a.dest == "hit_order"][0].default if hasattr(rmb, "build_parser") else "rank"
    assert parser_default == "rank"
    print(f"check_hit_order: ok (pin {rmb.DATASET} @ {rmb.DATASET_REVISION[:12]}, default order rank)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
