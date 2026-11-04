#!/usr/bin/env python3
"""Self-check for the cost and latency block (W1.8, #79) on every runner that writes one:
run_longmemeval.py, run_locomo.py and run_memory_bench.py (MemoryAgentBench).

Each runner's own main() is driven end to end over a fake run: a fake memory server (store, search,
/config with its hosted-call counters) answers the HTTP calls, a fake vendor answers the chat
completions with fixed token usage, and a small synthetic dataset stands in for the benchmark's
file. Nothing leaves the process: no server, no model, no network, no spend. The final results file
the runner writes is then read back and every field of its `cost` block must be filled -- ingest wall
time and turns included -- because a field that silently stays null reads as "this cost nothing"
when the truth is "this was never measured" (WORKING-AGREEMENT.md, observable toggles). The block's
numbers are checked against what the fake run did: turns sent, stores rejected, searches made,
hosted calls by role, the server's own counters.

The LongMemEval runner is also interrupted after one question and resumed from its checkpoint: the
resumed result must account for the ingestion and the hosted calls of both halves, not only the
second.

    python3 check_cost_block.py
"""

import glob
import json
import os
import sys
import tempfile
import threading
import time
import types

os.environ.setdefault("OPENAI_API_KEY", "unused-by-the-checks")

import requests  # noqa: E402

import instruments  # noqa: E402
import run_locomo  # noqa: E402
import run_longmemeval as lme  # noqa: E402
import run_memory_bench as bench  # noqa: E402

READER = "gpt-4o-mini-2024-07-18"
STORE_SECONDS = 0.004  # each fake store takes this long, so ingest wall time is measurably > 0
PROMPT_TOKENS, COMPLETION_TOKENS = 120, 7
SERVER_COUNTERS = {"factsCalls": "11", "rerankCalls": "0", "summarizerCalls": "3"}


class Interrupt(BaseException):
    """Raised by the fake server to stop a run the way a killed box does: not caught by the
    runner's per-question `except Exception`, so the checkpoint on disk is what survives."""


class FakeServer:
    """The memory server's HTTP surface as the runners use it. A text containing REJECT is refused
    on every attempt, so a store rejection is part of every fake run."""

    def __init__(self):
        self.lock = threading.Lock()
        self.memories = {}
        self.stores = 0
        self.rejected = 0
        self.searches = 0
        self.interrupt_at_search = None

    def response(self, status, data):
        resp = types.SimpleNamespace(status_code=status)
        resp.json = lambda: {"data": data}

        def raise_for_status():
            if status >= 400:
                raise requests.HTTPError(f"{status}")
        resp.raise_for_status = raise_for_status
        return resp

    def get(self, url, params=None, timeout=None, **_):
        if url.endswith("/api/v1/memories/types"):
            return self.response(200, [])
        if url.endswith("/api/v1/config"):
            config = {"build": "fake", "facts": "false", "construction": "fakefingerprint",
                      "construction.build.commit": "fake", **SERVER_COUNTERS}
            if params:  # a scope's own construction (#55)
                config["scopeConstruction"] = "fakefingerprint"
            return self.response(200, config)
        raise AssertionError(f"unexpected GET {url}")

    def post(self, url, json=None, timeout=None, **_):
        body = json or {}
        if url.endswith("/api/v1/memories"):
            time.sleep(STORE_SECONDS)
            with self.lock:
                if "REJECT" in body["text"]:
                    self.rejected += 1
                    return self.response(500, None)
                self.stores += 1
                memory_id = f"m{self.stores}"
                self.memories.setdefault(body["userId"], []).append(
                    {"id": memory_id, "text": body["text"], "sessionId": body.get("sessionId"),
                     "occurredAt": body.get("occurredAt"), "userId": body["userId"]})
            return self.response(200, {"id": memory_id})
        if url.endswith("/api/v1/memories/search"):
            with self.lock:
                self.searches += 1
                if self.interrupt_at_search is not None and self.searches == self.interrupt_at_search:
                    raise Interrupt()
            time.sleep(0.001)
            return self.response(200, list(self.memories.get(body["userId"], []))[: body.get("limit", 10)])
        raise AssertionError(f"unexpected POST {url}")


class FakeOpenAI:
    """A vendor that serves exactly the model asked for and reports fixed token usage. Its answer
    is valid for every judge the runners call: LongMemEval's (contains "yes"), the sufficiency
    judge's (starts with "yes"), and the Mem0 judge's (JSON with a label)."""

    calls = []

    def __init__(self, *_, **__):
        self.chat = types.SimpleNamespace(completions=types.SimpleNamespace(create=self.create))

    def create(self, model, messages, **kwargs):
        FakeOpenAI.calls.append(model)
        content = '{"label": "CORRECT"}' if kwargs.get("response_format") else "yes, it is there"
        return types.SimpleNamespace(
            model=model,
            usage=types.SimpleNamespace(prompt_tokens=PROMPT_TOKENS, completion_tokens=COMPLETION_TOKENS),
            choices=[types.SimpleNamespace(message=types.SimpleNamespace(content=content))])


def install(server):
    requests.get, requests.post = server.get, server.post
    for module in (bench, lme, run_locomo, instruments):
        module.OpenAI = FakeOpenAI
    FakeOpenAI.calls = []


def run_main(module_main, argv):
    saved = sys.argv
    sys.argv = ["runner"] + argv
    try:
        module_main()
    finally:
        sys.argv = saved


def final_result(out_dir):
    files = sorted(glob.glob(os.path.join(out_dir, "results_*.json")))
    assert len(files) == 1, f"one final results file expected in {out_dir}, found {files}"
    return json.load(open(files[0], encoding="utf-8"))


def assert_filled(cost, label):
    """Every field of the block is filled: the generic guard the runners print and record."""
    missing = instruments.unfilled_cost_fields(cost)
    assert not missing, f"{label}: cost fields left unfilled {missing}: {json.dumps(cost, indent=1)}"
    assert cost["ingest_wall_s"] > 0, f"{label}: ingest wall time must be measured, got {cost['ingest_wall_s']}"
    assert cost.get("unfilled") == [], f"{label}: the runner must record its unfilled fields (none here), got {cost.get('unfilled')}"


# --- LongMemEval -------------------------------------------------------------------------------

def lme_entry(i):
    return {
        "question_id": f"q{i}", "question_type": "single-session-user", "question": f"what did I say {i}?",
        "answer": "that", "question_date": "2023/05/30 (Tue) 10:00",
        "haystack_session_ids": [f"s{i}a", f"s{i}b"],
        "haystack_dates": ["2023/05/20 (Sat) 10:00", "2023/05/21 (Sun) 10:00"],
        "haystack_sessions": [
            [{"role": "user", "content": f"u{i} one"}, {"role": "assistant", "content": "ok"},
             {"role": "user", "content": f"u{i} two"}, {"role": "assistant", "content": "ok"}],
            [{"role": "user", "content": f"u{i} three" + (" REJECT" if i == 0 else "")},
             {"role": "assistant", "content": "ok"}],
        ],
    }


LME_QUESTIONS = [lme_entry(i) for i in range(3)]
LME_TURNS = 3 * 3  # user turns only, the benchmark's index


def lme_args(out_dir, extra=()):
    return ["--dataset", "unused", "--output-dir", out_dir, "--run-tag", "fake", "--retrieve-num", "5",
            "--store-workers", "2", "--checkpoint-every", "1", *extra]


def check_longmemeval():
    lme.load_dataset = lambda path, allow, spec=None: (LME_QUESTIONS, "0" * 64)

    # one whole run
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(lme.main, lme_args(out))
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "LongMemEval")
    assert cost["ingest_turns"] == LME_TURNS, cost
    assert cost["store_rejections"] == 1 == server.rejected, cost
    assert cost["search_ms"]["n"] == 3 == server.searches, cost
    assert cost["hosted_calls_by_role"] == {"reader": 3, "judge": 3}, cost
    assert cost["tokens_by_role"]["reader"] == {"calls": 3, "prompt_tokens": 3 * PROMPT_TOKENS,
                                                "completion_tokens": 3 * COMPLETION_TOKENS}, cost
    assert cost["reader_tokens_in_mean"] == PROMPT_TOKENS, cost
    assert cost["server_hosted_calls"] == SERVER_COUNTERS, cost
    ingest = result["ingest"]
    assert ingest["turns_sent"] == LME_TURNS and ingest["turns_stored"] == LME_TURNS - 1, ingest
    assert ingest["seconds"] == cost["ingest_wall_s"] and ingest["store_rejections"] == cost["store_rejections"], \
        "the cost block and the result's ingest record are one measurement"

    # interrupted after the first question, then resumed from its checkpoint
    server = FakeServer()
    server.interrupt_at_search = 2
    install(server)
    with tempfile.TemporaryDirectory() as out:
        try:
            run_main(lme.main, lme_args(out))
            raise AssertionError("the fake interrupt did not stop the run")
        except Interrupt:
            pass
        partial = glob.glob(os.path.join(out, "partial_*.json"))
        assert len(partial) == 1, partial
        first = json.load(open(partial[0], encoding="utf-8"))
        assert first["ingest"].get("turns_sent") == 3, \
            f"a checkpoint must carry the ingestion done so far, got {first['ingest']}"
        server.interrupt_at_search = None
        run_main(lme.main, lme_args(out, ["--resume", partial[0]]))
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "LongMemEval resumed")
    assert len(result["rows"]) == 3, len(result["rows"])
    assert cost["ingest_turns"] == LME_TURNS, f"resumed ingest must count both halves: {cost}"
    assert cost["store_rejections"] == 1, cost
    assert cost["hosted_calls_by_role"] == {"reader": 3, "judge": 3}, f"resumed calls must count both halves: {cost}"
    assert sum(cost["hosted_calls"].values()) == 6, cost
    assert cost["tokens_by_role"]["judge"]["prompt_tokens"] == 3 * PROMPT_TOKENS, cost
    assert cost["search_ms"]["n"] == 3, f"one search per kept question across both halves: {cost}"
    # a floor arm never touches the server: its server fields are excused by name, the rest filled
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(lme.main, lme_args(out, ["--floor"]))
        result = final_result(out)
    cost = result["cost"]
    assert server.stores == 0 and server.searches == 0
    assert cost["unfilled"] == [] and cost["excused"] == sorted(instruments.SERVER_COST_FIELDS), cost
    assert cost["hosted_calls_by_role"] == {"reader": 3, "judge": 3} and cost["reader_tokens_in_mean"] == PROMPT_TOKENS, cost
    print("  LongMemEval: whole, resumed and floor runs fill every cost field they can")


# --- LoCoMo ------------------------------------------------------------------------------------

def locomo_conversation(i):
    return {
        "sample_id": f"conv-{i}",
        "conversation": {
            "speaker_a": "Ann", "speaker_b": "Bob",
            "session_1_date_time": "1:56 pm on 8 May, 2023",
            "session_1": [{"speaker": "Ann", "dia_id": "D1:1", "text": f"hello {i}"},
                          {"speaker": "Bob", "dia_id": "D1:2", "text": f"hi {i}" + (" REJECT" if i == 0 else "")},
                          {"speaker": "Ann", "dia_id": "D1:3", "text": f"bye {i}"}],
        },
        "qa": [{"question": f"who said hello {i}?", "answer": "Ann", "evidence": ["D1:1"], "category": 1},
               {"question": f"when {i}?", "answer": "May 2023", "evidence": ["D1:1"], "category": 2}],
    }


def check_locomo():
    data = [locomo_conversation(i) for i in range(2)]
    run_locomo.load_dataset = lambda path, allow: (data, "0" * 64)
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(run_locomo.main, ["--dataset", "unused", "--output-dir", out, "--run-tag", "fake",
                                   "--retrieve-num", "5", "--store-workers", "2"])
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "LoCoMo")
    assert cost["ingest_turns"] == 6, cost
    assert cost["store_rejections"] == 1 == server.rejected, \
        f"LoCoMo rows carry no store_failures; the rejection must still be counted: {cost}"
    assert cost["search_ms"]["n"] == 4 == server.searches, cost
    assert cost["hosted_calls_by_role"] == {"reader": 4, "judge": 4}, cost
    assert cost["server_hosted_calls"] == SERVER_COUNTERS, cost
    print("  LoCoMo: every cost field filled")


# --- MemoryAgentBench --------------------------------------------------------------------------

def check_memoryagentbench():
    samples = [{"context": f"Statement {i}: the sky is blue. " * 3 + ("REJECT" if i == 0 else ""),
                "questions": [f"what colour {i}?", f"what else {i}?"], "answers": [["blue"], ["sky"]],
                "metadata": {"source": f"fake_{i}"}} for i in range(2)]
    bench.load_dataset = lambda name, split=None, revision=None: samples
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(bench.main, ["--competency", "Conflict_Resolution", "--output-dir", out, "--run-tag", "fake",
                              "--store-workers", "2", "--chunk-size", "8", "--chunk-overlap", "0"])
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "MemoryAgentBench")
    chunks = sum(len(bench.chunks_for(s["context"], "window", 8, 0)) for s in samples)
    assert cost["ingest_turns"] == chunks, f"chunks sent {chunks}: {cost}"
    assert cost["store_rejections"] == 1, cost
    assert server.rejected == 2, "the rejected chunk is retried once before it counts"
    assert server.stores == chunks - 1, server.stores
    assert cost["search_ms"]["n"] == 4 == server.searches, cost
    assert cost["hosted_calls_by_role"] == {"reader": 4}, cost
    assert cost["server_hosted_calls"] == SERVER_COUNTERS, cost
    print("  MemoryAgentBench: every cost field filled")


# --- the guard itself --------------------------------------------------------------------------

def check_guard():
    """A null field is named, never passed over; a dependent field can be excused only by name."""
    usage = instruments.Usage()
    full = instruments.cost_block({"reader": usage}, {"reader": {READER: 1}}, [10.0], [{"reader_tokens_in": 5}],
                                  ingest={"seconds": 1.5, "turns_stored": 4, "store_rejections": 0},
                                  server_after=SERVER_COUNTERS)
    assert instruments.unfilled_cost_fields(full) == [], full
    for key, broken in (("ingest_wall_s", None), ("ingest_turns", None), ("store_rejections", None),
                        ("server_hosted_calls", None), ("reader_tokens_in_mean", None),
                        ("search_ms", {"p50": None, "p95": None, "n": 0, "mean": None}), ("hosted_calls", {})):
        assert key in instruments.unfilled_cost_fields(dict(full, **{key: broken})), f"null {key} must be named"
    # the pre-fix shape: an ingest record with no turns count leaves ingest_turns null
    old = instruments.cost_block({"reader": usage}, {"reader": {READER: 1}}, [10.0], [{"reader_tokens_in": 5}],
                                 ingest={"seconds": 1.5, "turns_stored": None})
    assert "ingest_turns" in instruments.unfilled_cost_fields(old), old
    assert "server_hosted_calls" in instruments.unfilled_cost_fields(
        instruments.cost_block({}, {}, [], [], server_after={"build": "old-jar-without-counters"})), \
        "a server that reports no counters is unfilled, not an empty success"
    # a floor arm never searches or ingests: those fields are excused by name, the rest still checked
    floor = instruments.cost_block({"reader": usage}, {"reader": {READER: 1}}, [], [{"reader_tokens_in": 5}])
    assert instruments.unfilled_cost_fields(floor, excused=instruments.SERVER_COST_FIELDS) == [], floor
    print("  guard: null fields are named")


def main():
    check_guard()
    check_longmemeval()
    check_locomo()
    check_memoryagentbench()
    print("check_cost_block: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
