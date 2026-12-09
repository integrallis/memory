"""The summary tier the harness reads after the per-access split (#630, #631).

Since #630 the consolidation tier keeps one chain per access group, so a segment whose records
carry more than one policy holds one `summary.global` per lane. The harness asked for the global
with limit 1 and silently kept one lane's global. Each case here observes what a stand-in server
on loopback received and returned:

- the harness asks for every readable lane's global, returns them all, and counts them;
- the count is of globals the bench principal could read, not of lanes that exist;
- when the globals fill the limit the server applies (the request's, or the type's retrieveNum
  from /config, which replaces it), the count is flagged as a floor;
- the per-question row fields and the result file's block carry those counts, with per_sample the
  most any of the sample's questions read.

    python -m pytest -v test_summary_tier_lanes.py
"""

import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

import pytest

import model_ids
import run_memory_bench
import server_auth

DATED = "gpt-4o-mini-2024-07-18"


class TierServer(ThreadingHTTPServer):
    """Answers /api/v1/memories/search from a fixed store of summary records, filtered by the
    request's memoryType and cut to its limit, or to the type's retrieveNum when one is set (as the
    memory-server does), and /api/v1/config with that policy. Records every search body."""

    def __init__(self, records, retrieve_num=None):
        super().__init__(("127.0.0.1", 0), TierHandler)
        self.records = records
        self.retrieve_num = retrieve_num
        self.searches = []
        self.config_reads = 0


class TierHandler(BaseHTTPRequestHandler):
    def _reply(self, payload):
        body = json.dumps(payload).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def do_GET(self):  # noqa: N802 - http.server's name
        self.server.config_reads += 1
        policy = (f"retrieveNum={self.server.retrieve_num}" if self.server.retrieve_num
                  else "inherits")
        self._reply({"data": {"type.summary.global": policy, "type.summary.arc": "inherits"}})

    def do_POST(self):  # noqa: N802 - http.server's name
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        self.server.searches.append(body)
        memory_type = body.get("memoryType")
        limit = int(body.get("limit", 10))
        if memory_type == "summary.global" and self.server.retrieve_num:
            limit = self.server.retrieve_num
        matching = [r for r in self.server.records if r["memoryType"] == memory_type]
        self._reply({"data": matching[:limit]})

    def log_message(self, *args):
        pass


def record(memory_id, memory_type, access):
    return {"id": memory_id, "memoryType": memory_type, "text": f"{memory_id} text",
            "metadata": {"access": access}}


def lanes(count):
    """A segment of `count` readable lanes: each has its own global, one arc and two sections."""
    out = []
    for lane in range(count):
        access = "INTERNAL" if lane == 0 else f"CONFIDENTIAL-{lane}"
        out.append(record(f"global-{lane}", "summary.global", access))
        out.append(record(f"arc-{lane}", "summary.arc", access))
        out.append(record(f"section-{lane}-a", "summary.section", access))
        out.append(record(f"section-{lane}-b", "summary.section", access))
    return out


@pytest.fixture
def serve(monkeypatch):
    monkeypatch.setenv("MEMORY_AUTH", "none")
    monkeypatch.setenv("OPENAI_API_KEY", "unused-by-the-tier")
    monkeypatch.setattr(model_ids, "hosted_key", lambda start=None: "unused-by-the-tier")
    server_auth.reset()
    started = []

    def start(records, retrieve_num=None):
        server = TierServer(records, retrieve_num)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        started.append(server)
        client = run_memory_bench.MemoryServerClient(
            f"http://127.0.0.1:{server.server_address[1]}", "default", f"openai:{DATED}", 10)
        return server, client

    yield start
    for server in started:
        server.shutdown()
        server.server_close()
    server_auth.reset()


def globals_in(tier):
    return sorted(h["id"] for h in tier if h["memoryType"] == "summary.global")


def row(client, sample_idx, on_tier=True):
    """A question row as run() writes it: its sample and the tier fields."""
    return {"sample_idx": sample_idx, **run_memory_bench.tier_row_fields(client, on_tier)}


def test_two_lanes_return_both_globals_and_count_two(serve):
    server, client = serve(lanes(2))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert globals_in(tier) == ["global-0", "global-1"]
    assert client.last_tier_globals == 2
    assert client.last_tier_globals_capped is False
    asked = [s for s in server.searches if s["memoryType"] == "summary.global"]
    assert len(asked) == 1 and asked[0]["limit"] == run_memory_bench.TIER_GLOBAL_LIMIT, asked
    assert client.tier_global_limit == run_memory_bench.TIER_GLOBAL_LIMIT


def test_one_lane_counts_one(serve):
    _, client = serve(lanes(1))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert globals_in(tier) == ["global-0"]
    assert client.last_tier_globals == 1
    assert client.last_tier_globals_capped is False


def test_globals_that_fill_the_requested_limit_are_flagged_as_a_floor(serve):
    count = run_memory_bench.TIER_GLOBAL_LIMIT
    _, client = serve(lanes(count + 3))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert len(globals_in(tier)) == count
    assert client.last_tier_globals == count
    assert client.last_tier_globals_capped is True
    assert client.tier_global_cap_hits == 1


def test_a_type_retrieve_num_below_the_request_is_the_limit_that_applies(serve):
    # summary.global with retrieveNum=2 answers 2 of 3 lanes whatever the request asked for.
    server, client = serve(lanes(3), retrieve_num=2)

    client.summary_tier("what happened?", "user-1", "ns")
    client.summary_tier("and then?", "user-1", "ns")

    assert client.tier_global_limit == 2
    assert client.last_tier_globals == 2
    assert client.last_tier_globals_capped is True
    assert client.tier_global_cap_hits == 2
    assert server.config_reads == 1  # read once, on the first tier read


def test_rows_and_result_block_carry_the_counts_with_per_sample_the_most_read(serve):
    server, client = serve(lanes(2))
    rows = []
    client.summary_tier("q0", "user-1", "ns")
    rows.append(row(client, 0))
    # The same sample's next question reads fewer globals (one lane's global left the store);
    # per_sample keeps the most any of its questions read, not the last.
    server.records = lanes(1)
    client.summary_tier("q1", "user-1", "ns")
    rows.append(row(client, 0))
    server.records = lanes(3)
    client.summary_tier("q2", "user-2", "ns")
    rows.append(row(client, 1))
    rows.append(row(client, 2, on_tier=False))

    assert rows[0]["tier_globals_read"] == 2 and rows[0]["tier_globals_capped"] is False
    assert rows[1]["tier_globals_read"] == 1
    assert rows[2]["tier_globals_read"] == 3 and rows[2]["tier_globals_capped"] is False
    assert rows[3]["tier_globals_read"] is None and rows[3]["tier_globals_capped"] is None

    block = run_memory_bench.summary_tier_block(rows, client)

    assert block["per_sample"] == {"0": 2, "1": 3}
    assert block["max"] == 3
    assert block["global_limit_requested"] == run_memory_bench.TIER_GLOBAL_LIMIT
    assert block["global_limit_effective"] == run_memory_bench.TIER_GLOBAL_LIMIT
    assert block["global_limit_hits"] == 0
    assert "could read" in block["counts"]


def test_result_block_counts_capped_reads_and_the_effective_limit(serve):
    _, client = serve(lanes(4), retrieve_num=3)
    client.summary_tier("q0", "user-1", "ns")

    block = run_memory_bench.summary_tier_block([row(client, 0)], client)

    assert block["per_sample"] == {"0": 3}
    assert block["global_limit_effective"] == 3
    assert block["global_limit_hits"] == 1


def test_no_tier_question_writes_no_block(serve):
    _, client = serve(lanes(1))

    assert run_memory_bench.summary_tier_block([row(client, 0, on_tier=False)], client) is None


def test_effective_limit_reads_retrieve_num_and_otherwise_keeps_the_request():
    limit = run_memory_bench.effective_global_limit
    assert limit({"type.summary.global": "inherits"}) == run_memory_bench.TIER_GLOBAL_LIMIT
    assert limit({}) == run_memory_bench.TIER_GLOBAL_LIMIT
    assert limit({"type.summary.global": "extractClaims=true retrieveNum=7"}) == 7
    assert limit({"type.summary.global": "retrieveNum=80"}) == 80


def test_run_writes_the_row_fields_and_the_result_block():
    # The helpers above are tested directly; this proves run() uses them. A helper nobody calls is
    # a declaration without effect (the check_construction.py guard, applied here). Comment lines
    # are dropped first, so a commented-out call does not count.
    import inspect

    source = "\n".join(line for line in inspect.getsource(run_memory_bench.run).splitlines()
                       if not line.strip().startswith("#"))
    for needle in ("**tier_row_fields(client, summarization and args.lru_mode == \"tier\")",
                   "tier_block = summary_tier_block(results[\"individual_results\"], client)",
                   "results[\"summary_tier_globals\"] = tier_block"):
        assert needle in source, f"run_memory_bench.run() lost {needle}"
