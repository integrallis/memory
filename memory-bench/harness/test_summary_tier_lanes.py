"""The summary tier the harness reads after the per-access split (#630, #631).

Since #630 the consolidation tier keeps one chain per access group, so a segment whose records
carry more than one policy holds one `summary.global` per lane. The harness asked for the global
with limit 1 and silently kept one lane's global. Each case here observes what a stand-in server
on loopback received and returned: the harness must ask for every lane's global, return them all,
and report how many lanes it read. When the globals fill the request's limit, the count is a floor,
and the harness must say so rather than report it as the lane count.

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
    request's memoryType and cut to its limit, and records every search body it received."""

    def __init__(self, records):
        super().__init__(("127.0.0.1", 0), TierHandler)
        self.records = records
        self.searches = []


class TierHandler(BaseHTTPRequestHandler):
    def do_POST(self):  # noqa: N802 - http.server's name
        body = json.loads(self.rfile.read(int(self.headers.get("Content-Length") or 0)) or b"{}")
        self.server.searches.append(body)
        matching = [r for r in self.server.records if r["memoryType"] == body.get("memoryType")]
        payload = json.dumps({"data": matching[: int(body.get("limit", 10))]}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(payload)))
        self.end_headers()
        self.wfile.write(payload)

    def log_message(self, *args):
        pass


def record(memory_id, memory_type, access):
    return {"id": memory_id, "memoryType": memory_type, "text": f"{memory_id} text",
            "metadata": {"access": access}}


def lanes(count):
    """A segment of `count` lanes: each has its own global, one arc and two sections."""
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

    def start(records):
        server = TierServer(records)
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


def test_two_lanes_return_both_globals_and_report_two_lanes(serve):
    server, client = serve(lanes(2))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert globals_in(tier) == ["global-0", "global-1"]
    assert client.last_tier_lanes == 2
    assert client.last_tier_lanes_capped is False
    asked = [s for s in server.searches if s["memoryType"] == "summary.global"]
    assert len(asked) == 1 and asked[0]["limit"] > 2, asked


def test_one_lane_reports_one(serve):
    _, client = serve(lanes(1))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert globals_in(tier) == ["global-0"]
    assert client.last_tier_lanes == 1
    assert client.last_tier_lanes_capped is False


def test_globals_that_fill_the_limit_are_reported_as_a_floor(serve):
    count = run_memory_bench.TIER_GLOBAL_LIMIT
    _, client = serve(lanes(count + 3))

    tier = client.summary_tier("what happened?", "user-1", "ns")

    assert len(globals_in(tier)) == count
    assert client.last_tier_lanes == count
    assert client.last_tier_lanes_capped is True
    assert client.tier_lane_cap_hits == 1
