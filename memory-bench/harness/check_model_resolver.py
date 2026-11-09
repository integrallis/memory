#!/usr/bin/env python3
"""Self-check (#255): every runner resolves its models through model_ids, local first.

Two halves.

The resolver on its own: a bare id is refused with the prefix named, a hosted model is reached only
as ``openai:<dated snapshot>``, a local one as ``local:<id>`` on a configured OpenAI-compatible
endpoint that is not the vendor's, and an option left unset resolves to the configured local model
or refuses. A local client is driven against a stub endpoint on loopback, so the route is observed,
not assumed. The hosted key is read from ``projects/.env`` and never printed.

Every runner, as a subprocess, with no model flags and a key in its environment (as CI and a bench
box have one): it refuses, naming the opt-in, before it loads a dataset or calls anything. With a
local model configured and ``MEMORY_BENCH_RESOLVE_ONLY=1`` it reports what it resolved and stops:
local, for every model option. A prefixed hosted id resolves hosted; a bare one is a usage error.
The key never appears in any of that output.

No server, no model, no network. Needs the harness's dependencies (the runners import them).

    python3 check_model_resolver.py
"""

import ast
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import model_ids

HERE = os.path.dirname(os.path.abspath(__file__))
FAKE_KEY = "sk-check-model-resolver-" + "0123456789abcdef"
DATED = "gpt-4o-mini-2024-07-18"

# runner -> (the arguments it needs besides models, its model options as argparse dests)
RUNNERS = {
    "run_memory_bench.py": ([], ["model"]),
    "run_longmemeval.py": ([], ["model", "judge_model"]),
    "run_locomo.py": ([], ["model", "judge_model"]),
    "run_beam.py": ([], ["model", "judge_model"]),
    "run_longsession.py": ([], ["model", "judge_model"]),
    "run_longcontext.py": ([], ["model"]),
    "preflight.py": ([], ["model"]),
    "reader_recovery.py": ([], ["model"]),
    "record_size_answers.py": ([], ["model"]),
    "icl_semantic.py": ([], ["model"]),
    "eventqa_control.py": (["--blind"], ["model"]),
    "judge_lru.py": (["--results", "unused.json"], ["judge_model"]),
    "extract_claim_graph.py": ([], ["model"]),
    "vendor_judge.py": (["rejudge", "--dataset", "d", "--judged", "j", "--out", "o"], ["model"]),
}
# Models HippoRAG itself calls have no local route in run_hipporag.py: unset, they refuse even when a
# local reader is configured.
HIPPO = ("run_hipporag.py", ["model", "hippo_llm", "hippo_embed"])
# Runners that write a result file: the resolved models go into it.
WRITERS = ("run_memory_bench.py", "run_longmemeval.py", "run_locomo.py", "run_beam.py",
           "run_longsession.py", "run_longcontext.py", "run_hipporag.py", "judge_lru.py", "arena.py",
           "extract_claim_graph.py", "vendor_judge.py")


def flag(dest):
    return "--" + dest.replace("_", "-")


def env(**extra):
    base = {k: v for k, v in os.environ.items() if not k.startswith(("MEMORY_BENCH_", "OPENAI_"))}
    base.update({"OPENAI_API_KEY": FAKE_KEY, "PYTHONDONTWRITEBYTECODE": "1",
                 "HF_DATASETS_OFFLINE": "1", "HF_HUB_OFFLINE": "1"})
    base.update(extra)
    return base


def run(script, args, **extra):
    proc = subprocess.run([sys.executable, script, *args], cwd=HERE, env=env(**extra),
                          capture_output=True, text=True, timeout=120)
    out = proc.stdout + proc.stderr
    assert FAKE_KEY not in out, f"{script} printed the API key"
    return proc.returncode, out


def refuses(expected_substring, fn, *args, **kwargs):
    try:
        fn(*args, **kwargs)
    except (ValueError, SystemExit) as exc:
        assert expected_substring in str(exc), f"{expected_substring!r} not in {exc}"
        assert FAKE_KEY not in str(exc)
        return str(exc)
    raise AssertionError(f"{fn.__name__}{args} did not refuse")


@contextlib.contextmanager
def environ(base=None, **overrides):
    values = {**(base or {}), **overrides}
    saved = {k: os.environ.get(k) for k in values}
    try:
        for k, v in values.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v
        yield
    finally:
        for k, v in saved.items():
            if v is None:
                os.environ.pop(k, None)
            else:
                os.environ[k] = v


class Stub(BaseHTTPRequestHandler):
    """An OpenAI-compatible chat endpoint that records what reached it."""
    seen = []

    def do_POST(self):  # noqa: N802 - the stdlib's name
        body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        Stub.seen.append((self.path, body.get("model"), self.headers.get("Authorization", "")))
        reply = json.dumps({"id": "x", "object": "chat.completion", "created": 0, "model": body.get("model"),
                            "choices": [{"index": 0, "finish_reason": "stop",
                                         "message": {"role": "assistant", "content": "OK"}}],
                            "usage": {"prompt_tokens": 1, "completion_tokens": 1, "total_tokens": 2}}).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(reply)))
        self.end_headers()
        self.wfile.write(reply)

    def log_message(self, *args):
        pass


def resolver_checks():
    unset = dict(MEMORY_BENCH_LOCAL_BASE_URL=None, MEMORY_BENCH_LOCAL_MODEL=None,
                 MEMORY_BENCH_LOCAL_EMBED_MODEL=None, OPENAI_API_KEY=FAKE_KEY)
    with environ(unset):
        # a bare id names the opt-in and is never taken as hosted
        refuses(f"openai:{DATED}", model_ids.parse, "--model", DATED)
        # hosted: prefixed, and still a dated snapshot
        ref = model_ids.parse("--model", f"openai:{DATED}")
        assert (ref, ref.route, ref.hosted, ref.configured) == (DATED, "hosted", True, f"openai:{DATED}")
        refuses("alias", model_ids.parse, "--model", "openai:gpt-4o-mini")
        refuses("unknown provider", model_ids.parse, "--model", "anthropic:x")
        # unset with no local model configured: a refusal that names both ways forward
        message = refuses("no local model is configured", model_ids.resolve, "--model", None)
        assert "MEMORY_BENCH_LOCAL_MODEL" in message and "openai:" in message, message
        refuses("MEMORY_BENCH_LOCAL_BASE_URL", model_ids.parse, "--model", "local:qwen3-4b")
    with environ(unset, MEMORY_BENCH_LOCAL_BASE_URL="https://api.openai.com/v1"):
        refuses("hosted endpoint", model_ids.parse, "--model", "local:qwen3-4b")
    with environ(unset, MEMORY_BENCH_LOCAL_BASE_URL="http://127.0.0.1:1/v1",
                 MEMORY_BENCH_LOCAL_MODEL="qwen3-4b"):
        ref = model_ids.resolve("--model", None)
        assert (ref, ref.route, ref.local) == ("qwen3-4b", "local", True), ref.record()
        assert ref.record() == {"configured": "local:qwen3-4b", "id": "qwen3-4b", "route": "local",
                                "base_url": "http://127.0.0.1:1/v1"}, ref.record()
        # a local model is not held to the vendor's dated-snapshot rule
        assert model_ids.parse("--model", "local:gemma-3-4b").route == "local"
        # the embedding role has its own default
        refuses("MEMORY_BENCH_LOCAL_EMBED_MODEL", model_ids.resolve, "--model", None, role="embedding")
    with environ(unset, MEMORY_BENCH_LOCAL_BASE_URL="http://127.0.0.1:1/v1",
                 MEMORY_BENCH_LOCAL_MODEL=f"openai:{DATED}"):
        refuses("local", model_ids.resolve, "--model", None)  # a default is never hosted

    # The local route reaches the configured endpoint and nothing else.
    server = HTTPServer(("127.0.0.1", 0), Stub)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    try:
        base = f"http://127.0.0.1:{server.server_port}/v1"
        with environ(unset, MEMORY_BENCH_LOCAL_BASE_URL=base, MEMORY_BENCH_LOCAL_MODEL="qwen3-4b"):
            ref = model_ids.resolve("--model", None)
            reply = model_ids.client(ref, timeout=10, max_retries=0).chat.completions.create(
                model=ref, messages=[{"role": "user", "content": "Say OK."}], max_tokens=1)
            assert reply.choices[0].message.content == "OK"
            assert Stub.seen == [("/v1/chat/completions", "qwen3-4b", "Bearer local")], Stub.seen
            assert FAKE_KEY not in json.dumps(Stub.seen), "the hosted key went to the local endpoint"
    finally:
        server.shutdown()

    # A client is never built from an unparsed id.
    refuses(f"openai:{DATED}", model_ids.client, DATED)

    # The hosted key: projects/.env, then the environment; never printed, never in a refusal.
    with tempfile.TemporaryDirectory() as tmp:
        projects = os.path.join(tmp, "projects")
        start = os.path.join(projects, "memory", "memory-bench", "harness")
        os.makedirs(start)
        with open(os.path.join(projects, ".env"), "w") as f:
            f.write(f"OTHER=1\nOPENAI_API_KEY=\"{FAKE_KEY}\"\n")
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed), \
                environ(OPENAI_API_KEY=None):
            assert model_ids.hosted_key(start=start) == FAKE_KEY
        assert printed.getvalue() == "", printed.getvalue()
        os.remove(os.path.join(projects, ".env"))
        with environ(OPENAI_API_KEY=None):
            message = refuses("projects/.env", model_ids.hosted_key, start=start)
            assert FAKE_KEY not in message


def runner_checks():
    local = dict(MEMORY_BENCH_LOCAL_BASE_URL="http://127.0.0.1:1/v1", MEMORY_BENCH_LOCAL_MODEL="qwen3-4b",
                 MEMORY_BENCH_LOCAL_EMBED_MODEL="qwen3-embedding-0.6b")
    for script, (args, dests) in RUNNERS.items():
        code, out = run(script, args)
        assert code != 0 and "no local model is configured" in out, f"{script} with no model:\n{out[-800:]}"

        code, out = run(script, args, MEMORY_BENCH_RESOLVE_ONLY="1", **local)
        assert code == 0, f"{script} resolve-only exited {code}:\n{out[-800:]}"
        resolved = json.loads(out.strip().splitlines()[-1])
        for dest in dests:
            assert resolved[dest]["route"] == "local", f"{script} {dest}: {resolved}"

        dated = [a for d in dests for a in (flag(d), f"openai:{DATED}")]
        if script == "icl_semantic.py":
            dated = ["--model", "openai:text-embedding-3-small"]
        code, out = run(script, args + dated, MEMORY_BENCH_RESOLVE_ONLY="1")
        assert code == 0, f"{script} prefixed:\n{out[-800:]}"
        resolved = json.loads(out.strip().splitlines()[-1])
        for dest in dests:
            assert resolved[dest]["route"] == "hosted", f"{script} {dest}: {resolved}"

        code, out = run(script, args + [flag(dests[0]), DATED])
        assert code == 2 and f"openai:{DATED}" in out, f"{script} bare id:\n{out[-800:]}"
        print(f"  {script}: unset refuses, local resolves local, openai: resolves hosted, bare refused")

    script, dests = HIPPO
    code, out = run(script, [], MEMORY_BENCH_RESOLVE_ONLY="1", **local)
    assert code != 0 and "--hippo-llm" in out, f"{script}:\n{out[-800:]}"
    hosted = ["--model", f"openai:{DATED}", "--hippo-llm", f"openai:{DATED}", "--hippo-embed",
              "openai:text-embedding-3-large"]
    code, out = run(script, hosted, MEMORY_BENCH_RESOLVE_ONLY="1")
    assert code == 0, out[-800:]
    resolved = json.loads(out.strip().splitlines()[-1])
    assert all(resolved[d]["route"] == "hosted" for d in dests), resolved
    print(f"  {script}: HippoRAG's own models refuse unset; openai: resolves hosted")

    # arena.py's judge is optional (unset, a human chooses); named, it obeys the same rule
    code, out = run("arena.py", ["run", "pairs.jsonl", "--out", "o.jsonl", "--judge", DATED])
    assert code == 2 and f"openai:{DATED}" in out, out[-800:]


def recording_checks():
    """The resolved models reach the result file of every runner that writes one."""
    for script in WRITERS:
        tree = ast.parse(open(os.path.join(HERE, script), encoding="utf-8").read())
        calls = {ast.unparse(n.func) for n in ast.walk(tree) if isinstance(n, ast.Call)}
        assert "model_ids.provenance" in calls, f"{script} does not record model_ids.provenance()"


def main():
    resolver_checks()
    print("ok: resolver (bare refused, openai: hosted and dated, local: on a non-vendor endpoint, unset "
          "local or refused, key from projects/.env and never printed)")
    runner_checks()
    recording_checks()
    print(f"ok: {len(RUNNERS) + 2} runners resolve through model_ids; {len(WRITERS)} record what they resolved")
    return 0


if __name__ == "__main__":
    sys.exit(main())
