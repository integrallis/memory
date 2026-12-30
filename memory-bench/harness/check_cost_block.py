#!/usr/bin/env python3
"""Self-check for the cost and latency block (W1.8, #79) on every runner that writes one:
run_longmemeval.py, run_locomo.py, run_memory_bench.py (MemoryAgentBench), run_beam.py (BEAM) and
run_longsession.py (the long-session arm). A field a runner cannot fill must be excused by name with
its reason; one left null without a reason fails.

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
# The fake server requires this token on every request, as memory-server does (#187); the runners
# read it through server_auth, so a call that forgot its header fails the check.
CHECK_TOKEN = "check-cost-block-token-0123456789abcdef"
os.environ["MEMORY_TOKEN"] = CHECK_TOKEN
os.environ.pop("MEMORY_AUTH", None)

import openai  # noqa: E402
import requests  # noqa: E402

import instruments  # noqa: E402
import model_ids  # noqa: E402
import run_beam  # noqa: E402
import run_locomo  # noqa: E402
import run_longmemeval as lme  # noqa: E402
import run_longsession  # noqa: E402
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

    def __init__(self, auto_compact="true"):
        self.lock = threading.Lock()
        self.memories = {}
        self.sessions = {}
        self.stores = 0
        self.rejected = 0
        self.searches = 0
        self.appends = 0
        self.interrupt_at_search = None
        self.auto_compact = auto_compact  # the long-session runner's arm, read from /config

    def authorize(self, url, headers):
        """Every request carries the server's API token (#187), as the real server requires."""
        if (headers or {}).get("Authorization") != f"Bearer {CHECK_TOKEN}":
            raise AssertionError(f"request to {url} without the API token: headers={headers!r}")

    def response(self, status, data):
        resp = types.SimpleNamespace(status_code=status)
        resp.json = lambda: {"data": data}

        def raise_for_status():
            if status >= 400:
                raise requests.HTTPError(f"{status}")
        resp.raise_for_status = raise_for_status
        return resp

    def get(self, url, params=None, timeout=None, headers=None, **_):
        self.authorize(url, headers)
        if url.endswith("/api/v1/memories/types"):
            return self.response(200, [])
        if url.endswith("/api/v1/config"):
            config = {"build": "fake", "facts": "false", "construction": "fakefingerprint",
                      "construction.build.commit": "fake", "sessionAutoCompact": self.auto_compact,
                      "sessionMaxTokens": "4000", "sessionKeepRecent": "4", "sessionCompactions": str(self.appends),
                      "factsRoute": "hosted", "rerankRoute": "hosted", "summarizerRoute": "hosted",
                      **SERVER_COUNTERS}
            if params and "namespace" in params and "userId" in params and "/sessions/" not in url:
                config["scopeConstruction"] = "fakefingerprint"  # a scope's own construction (#55)
            return self.response(200, config)
        if "/api/v1/sessions/" in url:
            session = url.rsplit("/", 1)[1]
            return self.response(200, {"summary": "earlier turns folded", "messages": list(self.sessions.get(session, []))})
        raise AssertionError(f"unexpected GET {url}")

    def delete(self, url, params=None, timeout=None, headers=None, **_):
        self.authorize(url, headers)
        self.sessions.pop(url.rsplit("/", 1)[1], None)
        return self.response(200, None)

    def post(self, url, json=None, timeout=None, headers=None, **_):
        self.authorize(url, headers)
        body = json or {}
        if url.endswith("/messages"):  # the long-session runner's working-memory append
            time.sleep(STORE_SECONDS)
            session = url.split("/api/v1/sessions/")[1].split("/")[0]
            with self.lock:
                if "REJECT" in body["content"]:
                    self.rejected += 1
                    return self.response(500, None)
                self.appends += 1
                self.sessions.setdefault(session, []).append({"role": body["role"], "content": body["content"]})
                self.memories.setdefault(body["userId"], []).append(
                    {"id": f"s{self.appends}", "text": body["content"], "occurredAt": body.get("occurredAt")})
            return self.response(200, {"compacted": 0, "promoted": 0})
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
    requests.get, requests.post, requests.delete = server.get, server.post, server.delete
    openai.OpenAI = FakeOpenAI  # model_ids.client imports it when it builds a client
    model_ids.hosted_key = lambda start=None: "unused-by-the-checks"  # the fake vendor needs none
    FakeOpenAI.calls = []


# The models each runner was driven with before #255 made them explicit: its old defaults, named.
JUDGES = {lme.main: "gpt-4o-2024-08-06", run_locomo.main: READER, run_beam.main: "gpt-4o-2024-08-06",
          run_longsession.main: "gpt-4o-2024-08-06"}


def run_main(module_main, argv):
    saved = sys.argv
    models = ["--model", f"openai:{READER}"]
    if module_main in JUDGES:
        models += ["--judge-model", f"openai:{JUDGES[module_main]}"]
    sys.argv = ["runner"] + models + argv
    try:
        module_main()
    finally:
        sys.argv = saved


def final_result(out_dir):
    files = sorted(glob.glob(os.path.join(out_dir, "results_*.json")))
    assert len(files) == 1, f"one final results file expected in {out_dir}, found {files}"
    result = json.load(open(files[0], encoding="utf-8"))
    # the models as named and the route each took are part of the result (#255)
    reader = (result.get("models") or {}).get("model")
    assert reader == {"configured": f"openai:{READER}", "id": READER, "route": "hosted"}, result.get("models")
    assert result["reader_model"] == READER, result["reader_model"]
    return result


def assert_filled(cost, label):
    """Every field of the block is filled: the generic guard the runners print and record."""
    missing = instruments.unfilled_cost_fields(cost)
    assert not missing, f"{label}: cost fields left unfilled {missing}: {json.dumps(cost, indent=1)}"
    assert cost["ingest_wall_s"] > 0, f"{label}: ingest wall time must be measured, got {cost['ingest_wall_s']}"
    assert cost.get("unfilled") == [], f"{label}: the runner must record its unfilled fields (none here), got {cost.get('unfilled')}"
    assert cost.get("ingest_unit"), f"{label}: the block must name what one ingested unit is, got {cost.get('ingest_unit')!r}"
    assert all(isinstance(r, str) and r for r in (cost.get("excused") or {}).values()), \
        f"{label}: an excused field needs its reason: {cost.get('excused')}"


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
    assert cost["hosted_calls_by_role"] == {"reader": 4, "judge": 4}, cost
    assert cost["preflight_calls_by_role"] == {"reader": 1, "judge": 1}, cost
    assert cost["tokens_by_role"]["reader"] == {"calls": 4, "prompt_tokens": 4 * PROMPT_TOKENS,
                                                "completion_tokens": 4 * COMPLETION_TOKENS}, cost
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
    assert cost["hosted_calls_by_role"] == {"reader": 5, "judge": 5}, f"resumed calls must count both halves: {cost}"
    assert cost["preflight_calls_by_role"] == {"reader": 2, "judge": 2}, cost
    assert sum(cost["hosted_calls"].values()) == 10, cost
    assert cost["tokens_by_role"]["judge"]["prompt_tokens"] == 5 * PROMPT_TOKENS, cost
    assert cost["search_ms"]["n"] == 3, f"one search per kept question across both halves: {cost}"
    # a floor arm never touches the server: its server fields are excused by name, the rest filled
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(lme.main, lme_args(out, ["--floor"]))
        result = final_result(out)
    cost = result["cost"]
    assert server.stores == 0 and server.searches == 0
    assert cost["unfilled"] == [] and set(cost["excused"]) == set(instruments.SERVER_COST_FIELDS), cost
    assert all(isinstance(r, str) and r for r in cost["excused"].values()), f"every excused field carries its reason: {cost}"
    assert cost["hosted_calls_by_role"] == {"reader": 4, "judge": 4} and cost["reader_tokens_in_mean"] == PROMPT_TOKENS, cost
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
    assert cost["hosted_calls_by_role"] == {"reader": 5, "judge": 5}, cost
    assert cost["preflight_calls_by_role"] == {"reader": 1, "judge": 1}, cost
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
    # a floor arm never searches or ingests: those fields are excused by name with a reason, the rest still checked
    excused = instruments.runner_excused(no_server=True, no_reader=False)
    floor = instruments.cost_block({"reader": usage}, {"reader": {READER: 1}}, [], [{"reader_tokens_in": 5}], excused=excused)
    assert floor["unfilled"] == [] and floor["excused"] == excused, floor
    for bare in (("search_ms",), {"search_ms": ""}, {"search_ms": None}):
        try:
            instruments.cost_block({}, {}, [], [], excused=bare)
            raise AssertionError(f"an excuse without a reason must be refused: {bare!r}")
        except ValueError:
            pass
    print("  guard: null fields are named, excuses carry reasons")


# --- BEAM --------------------------------------------------------------------------------------

def beam_conversation(i):
    return {
        "conversation_id": str(i),
        "chat": [[{"role": "user", "content": f"u{i}a", "time_anchor": "March-15-2024"},
                  {"role": "assistant", "content": f"a{i}a" + (" REJECT" if i == 0 else ""), "time_anchor": None},
                  {"role": "user", "content": f"u{i}b", "time_anchor": None},
                  {"role": "assistant", "content": f"a{i}b", "time_anchor": None}]],
        "probing_questions": {"abstention": [{"question": f"q{i}?", "rubric": ["n1", "n2"], "difficulty": "easy"}],
                              "information_extraction": [{"question": f"r{i}?", "rubric": ["n3"], "difficulty": "easy"}]},
    }


def check_beam():
    conversations = [beam_conversation(i) for i in range(2)]
    run_beam.load_split = lambda split, cache_dir: (conversations, {"repo": "fake/beam", "revision": "0" * 40})
    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(run_beam.main, ["--output-dir", out, "--run-tag", "fake", "--retrieve-num", "5", "--cutoffs", "2,5",
                                 "--store-workers", "2"])
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "BEAM")
    assert cost["ingest_unit"] == "pair", cost
    assert cost["ingest_turns"] == 4, f"two pairs per conversation: {cost}"
    assert cost["store_rejections"] == 1 == server.rejected, cost
    assert cost["search_ms"]["n"] == 4 == server.searches, cost
    # a reader call per question per cutoff (2), a judge call per rubric nugget per cutoff (3 nuggets per conversation)
    assert cost["hosted_calls_by_role"] == {"reader": 8, "judge": 12}, cost
    assert cost["reader_tokens_in_mean"] == PROMPT_TOKENS and cost["reader_tokens_in_n"] == 4, cost
    assert cost["server_hosted_calls"] == SERVER_COUNTERS, cost
    assert result["ingest"]["turns_sent"] == 4 and result["ingest"]["seconds"] == cost["ingest_wall_s"], result["ingest"]

    server = FakeServer()
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(run_beam.main, ["--output-dir", out, "--run-tag", "fake", "--floor"])
        result = final_result(out)
    cost = result["cost"]
    assert server.stores == 0 and server.searches == 0
    assert cost["unfilled"] == [] and set(cost["excused"]) == set(instruments.SERVER_COST_FIELDS), cost
    print("  BEAM: judged and floor runs fill every cost field they can")


# --- long session ------------------------------------------------------------------------------

def check_longsession():
    lme.load_dataset = lambda path, allow, spec=None: (LME_QUESTIONS, "0" * 64)
    server = FakeServer(auto_compact="true")
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(run_longsession.main, ["--dataset", "unused", "--output-dir", out, "--run-tag", "fake",
                                        "--recall-k", "5", "--workers", "2", "--checkpoint-every", "1"])
        result = final_result(out)
    cost = result["cost"]
    assert_filled(cost, "long session (compact)")
    every_turn = sum(len(s) for e in LME_QUESTIONS for s in e["haystack_sessions"])
    # question 0's REJECT turn is sent and refused, which ends its replay: the one turn after it is never sent
    assert cost["ingest_unit"] == "session message", cost
    assert cost["ingest_turns"] == every_turn - 1, f"turns sent, the rejected one included: {cost}"
    assert cost["store_rejections"] == 1 == server.rejected, cost
    assert cost["search_ms"]["n"] == 2 == server.searches, "the two questions that replayed whole recall once each"
    assert cost["hosted_calls_by_role"] == {"reader": 2, "judge": 2}, cost
    assert cost["server_hosted_calls"] == SERVER_COUNTERS, cost

    # the raw arm reads the transcript tail and never searches: search latency is excused, with its reason
    server = FakeServer(auto_compact="false")
    install(server)
    with tempfile.TemporaryDirectory() as out:
        run_main(run_longsession.main, ["--dataset", "unused", "--output-dir", out, "--run-tag", "fake",
                                        "--recall-k", "5", "--checkpoint-every", "1"])
        result = final_result(out)
    cost = result["cost"]
    assert server.searches == 0
    assert cost["unfilled"] == [] and list(cost["excused"]) == ["search_ms"], cost
    assert cost["ingest_wall_s"] > 0 and cost["server_hosted_calls"] == SERVER_COUNTERS, cost
    print("  long session: compact and raw runs fill every cost field they can")


def main():
    check_guard()
    check_longmemeval()
    check_locomo()
    check_memoryagentbench()
    check_beam()
    check_longsession()
    print("check_cost_block: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
