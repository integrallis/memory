#!/usr/bin/env python3
"""Self-check for the construction block result files carry (#55): `construction_record`,
`record_scope_construction` and `close_construction_record` in run_memory_bench.py, the scoped
/config request, and that every runner writing a memory-server result puts the block in it. No
server, no model, no files.

    python3 check_construction.py
"""

import inspect
import re
import os
import sys

# The scoped /config request carries the server's API token (#187); a fixed one stands in here.
os.environ["MEMORY_TOKEN"] = "check-construction-token-0123456789abcdef"
os.environ.pop("MEMORY_AUTH", None)

import run_memory_bench as rmb  # noqa: E402
import run_locomo  # noqa: E402
import run_longmemeval  # noqa: E402
import run_beam  # noqa: E402
import run_longsession  # noqa: E402

FINGERPRINT = "a" * 64
OTHER = "b" * 64

# The shape /api/v1/config serves (ConstructionConfigTest pins the server side of these keys).
SERVER_CONFIG = {
    "build": "0.0.1-SNAPSHOT",
    "buildCommit": "0" * 40,
    "facts": "true",
    "construction": FINGERPRINT,
    "construction.extractor.model": "gpt-4o-mini-2024-07-18",
    "construction.prompt.extractor": "c" * 64,
    "construction.vocabulary": "none",
    "construction.predicateKeying": "predicates=canon+vocabulary",
    "construction.chunking.documents": "client",
    "construction.chunking.longTextPolicy": "split-and-pool",
    "construction.embedder.model": "org.example:model-a",
    "construction.index": "VectorCollectionIndex",
    "construction.build.commit": "0" * 40,
    "construction.build.version": "0.0.1-SNAPSHOT",
    "constructionScopes": FINGERPRINT + "=3",
}
CHUNKING = {"chunker": "window", "chunk_size": 1000, "chunk_overlap": 100}


def refused(server_config):
    try:
        rmb.construction_record(server_config, CHUNKING)
    except SystemExit as exc:
        return "no construction record" in str(exc)
    return False


def uncommented(source):
    """The source with every whole-line and trailing # comment removed (strings holding a # are rare
    enough in these runners that a line-level strip is sufficient for this check)."""
    return re.sub(r"(?m)(^|\s)#.*$", r"\1", source)


def main():
    record = rmb.construction_record(SERVER_CONFIG, CHUNKING)
    assert record["status"] == "recorded" and record["fingerprint"] == FINGERPRINT, record
    assert record["fields"]["extractor.model"] == "gpt-4o-mini-2024-07-18"
    assert record["fields"]["prompt.extractor"] == "c" * 64
    assert record["fields"]["build.commit"] == "0" * 40
    assert "constructionScopes" not in record["fields"] and "facts" not in record["fields"], (
        "only construction.* keys are the record; the rest of /config is server_config's")
    assert record["client_chunking"] == CHUNKING and record["client_chunking"] is not CHUNKING
    assert record["scopes"] == {}

    # A build too old to report a construction is refused, never recorded as empty.
    assert refused({"build": "0.0.1-SNAPSHOT", "facts": "false"}), "a missing key must refuse"
    assert refused({**SERVER_CONFIG, "construction": "none"}), "a reported none must refuse"
    # No server at all (a floor or an external arm) is a recorded fact, not a refusal.
    assert rmb.construction_record({}, CHUNKING) == {"status": "no-server", "client_chunking": CHUNKING}

    # Each scope's own report is kept, and a scope built otherwise marks the run inconsistent.
    assert rmb.record_scope_construction(record, "bench_0", {"scopeConstruction": FINGERPRINT})
    assert "consistent" not in record
    assert not rmb.record_scope_construction(record, "bench_1", {"scopeConstruction": OTHER})
    assert record["scopes"] == {"bench_0": FINGERPRINT, "bench_1": OTHER} and record["consistent"] is False
    assert not rmb.record_scope_construction(record, "bench_2", {}), "a scope with no record is not the run's"
    assert record["scopes"]["bench_2"] == "none"
    assert rmb.record_scope_construction({"status": "no-server"}, "x", {}), "nothing to compare without a server"

    # After the run: the same construction keeps the record consistent; another one does not.
    clean = rmb.construction_record(SERVER_CONFIG, CHUNKING)
    rmb.record_scope_construction(clean, "bench_0", {"scopeConstruction": FINGERPRINT})
    assert rmb.close_construction_record(clean, SERVER_CONFIG)["consistent"] is True
    assert clean["fingerprint_after"] == FINGERPRINT
    restarted = rmb.construction_record(SERVER_CONFIG, CHUNKING)
    assert rmb.close_construction_record(restarted, {**SERVER_CONFIG, "construction": OTHER})["consistent"] is False
    errored = rmb.construction_record(SERVER_CONFIG, CHUNKING)
    assert rmb.close_construction_record(errored, {"error": "timeout"})["consistent"] is False

    # The scoped request carries the scope as query parameters; the unscoped one carries none.
    seen = []

    class Response:
        status_code = 200

        def raise_for_status(self):
            pass

        def json(self):
            return {"data": SERVER_CONFIG}

    original = rmb.server_auth.requests.get
    rmb.server_auth.requests.get = lambda url, params=None, timeout=None, headers=None, **_: seen.append((url, params)) or Response()
    try:
        client = rmb.MemoryServerClient.__new__(rmb.MemoryServerClient)
        client.base_url = "https://server"
        client.config()
        client.config("Conflict_Resolution", "bench_0")
    finally:
        rmb.server_auth.requests.get = original
    assert seen == [("https://server/api/v1/config", None),
                    ("https://server/api/v1/config", {"namespace": "Conflict_Resolution", "userId": "bench_0"})], seen

    # Every runner that writes a memory-server result writes the block into it: a helper nobody
    # calls is the declaration-without-effect failure this record exists to prevent.
    run_source = inspect.getsource(rmb.run)
    for needle in ('"construction": construction', "record_scope_construction(", "close_construction_record("):
        assert needle in run_source, f"run_memory_bench.run() lost {needle}"
    # A commented-out block is no block: the needles are matched on the source without comments.
    assert not re.search(r'"construction": bench\.construction_record\(\s*server_config',
                         uncommented('    # "construction": bench.construction_record(server_config=x, client_chunking={}),')), \
        "a commented-out construction block must not satisfy the check"
    for module in (run_locomo, run_longmemeval, run_beam, run_longsession):
        source = uncommented(inspect.getsource(module))
        assert re.search(r'"construction": bench\.construction_record\(\s*server_config', source), module.__name__
        assert "bench.close_construction_record(" in source, module.__name__

    print("check_construction: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
