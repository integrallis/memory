#!/usr/bin/env python3
"""Self-check: a failed model call never prints any part of the API key.

The rule: keys are never printed, not even partially. A hosted endpoint that refuses a call answers
with text the SDK puts into its exception, and that text can carry the key: a masked tail
(``sk-****abcd``), the whole key, an echoed ``Authorization: Bearer <key>`` header. Every runner
prints that exception when it retries, writes it into the result file when a question fails, and the
interpreter prints it again in the traceback when a run dies; ``vps/runarm.sh`` tees all of it into
the arm's log.

So a stub hosted endpoint on loopback answers every call with a 401 or 429 whose body carries a key
fragment, in each of those formats, and every runner's retry path is driven against it in a
subprocess (each runner's own judge or reader class, its own retry loop). The subprocess writes a
failure row the way the runners do and then lets the last exception escape, as a run that gives up
does. Its stdout, its stderr, the log they are teed into and the result file must contain no
substring of the configured key four characters or longer, and each must show that the retry path
really ran: a check whose call never failed would pass by never printing anything.

The redaction itself (``model_ids.redact``) is checked in-process: which keys it knows about (the
key in ``projects/.env``, the environment's, the local endpoint's), that it leaves ordinary text
alone, and that it is idempotent. ``check_hosted_defaults.py`` holds the static half: no runner
prints, logs or records an exception without passing it through ``model_ids.redact``.

The hosted key is never read here: the subprocesses replace ``model_ids.hosted_key`` with a fake key
before any client is built, so a key in ``projects/.env`` cannot reach the stub or the output.

    python3 check_key_redaction.py
"""

import ast
import contextlib
import io
import json
import os
import re
import subprocess
import sys
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

HERE = os.path.dirname(os.path.abspath(__file__))
# A fake key with no fragment that occurs in ordinary output (paths, tracebacks, messages).
FAKE_KEY = "sk-" + "Q7xZ9vKp2LmW8rTy4NbHjD3fGs6Ua1CeR5tY0wIo"
DATED = "gpt-4o-mini-2024-07-18"

# variant -> (status, the error message the endpoint returns), in the shapes the vendor SDK surfaces
VARIANTS = {
    "masked-tail": (401, f"Incorrect API key provided: sk-****{FAKE_KEY[-4:]}. You can find your API key "
                         "in your account settings."),
    "masked-both": (429, f"Rate limit reached for {DATED} on requests per min (RPM): Limit 3. Key "
                         f"{FAKE_KEY[:7]}{'*' * 20}{FAKE_KEY[-4:]}."),
    "full-key": (401, f"Incorrect API key provided: {FAKE_KEY}."),
    "bearer": (401, f"Invalid header Authorization: Bearer {FAKE_KEY}"),
    "bare-tail": (401, f"The key ending in {FAKE_KEY[-8:]} was revoked; {FAKE_KEY[-6:]} is not active."),
}

# path -> (what it prints when it retries, whether the call raises after its last attempt). Each is
# a runner's own model-calling code, driven through its own class.
PATHS = {
    "run_memory_bench.MemoryServerClient._complete": ("[openai] attempt 1 failed", True),
    "run_longmemeval.Judge.judge": ("[judge] attempt 1 failed", True),
    "run_locomo.Judge.judge": ("[judge] attempt 1 failed", True),
    "run_beam.NuggetJudge._json": (None, True),
    "instruments.SufficiencyJudge.judge": ("[sufficiency] attempt 1 failed", True),
    "extract_claim_graph.extract": ("chunk failed", False),
}


def fragments(key, size=4):
    return {key[i:i + size] for i in range(len(key) - size + 1)}


def leaked(text, key=FAKE_KEY):
    """Positions of key fragments in ``text``; reported by offset, never by the text itself."""
    return sorted({text.find(f) for f in fragments(key) if f in text})


# ----------------------------------------------------------------------------- the stub endpoint
class Stub(BaseHTTPRequestHandler):
    """Every request is refused with the variant named by the first path segment."""

    calls = []

    def do_POST(self):  # noqa: N802 - http.server's name
        variant = self.path.strip("/").split("/", 1)[0]
        status, message = VARIANTS[variant]
        Stub.calls.append((variant, self.path))
        self.rfile.read(int(self.headers.get("Content-Length") or 0))
        body = json.dumps({"error": {"message": message, "type": "invalid_request_error",
                                     "code": "invalid_api_key" if status == 401 else "rate_limit_exceeded"}})
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body.encode())

    def log_message(self, *args):
        pass


# ----------------------------------------------------------------------------- the subprocess
def drive(path, result_file):
    """Runs one runner's model call against the stub (``OPENAI_BASE_URL``), records the failure the way
    the runners record one, and lets the last exception escape as a run that gives up does."""
    import time

    import model_ids

    time.sleep = lambda seconds: None  # the runners back off for seconds between attempts
    model_ids.hosted_key = lambda start=None: os.environ["OPENAI_API_KEY"]  # never projects/.env here
    model = model_ids.parse("--model", f"openai:{DATED}")
    try:
        if path == "run_memory_bench.MemoryServerClient._complete":
            import run_memory_bench
            reader = run_memory_bench.MemoryServerClient("http://127.0.0.1:1", "default", model, 10)
            reader._complete([{"role": "user", "content": "q"}])
        elif path == "run_longmemeval.Judge.judge":
            import run_longmemeval
            judge = run_longmemeval.Judge(model)
            kind = next(k for k in judge.spec["templates"] if k != "abstention")
            judge.judge(kind, "q1", "q", "a", "h")
        elif path == "run_locomo.Judge.judge":
            import run_locomo
            run_locomo.Judge(model).judge("q", "g", "a")
        elif path == "run_beam.NuggetJudge._json":
            import run_beam
            run_beam.NuggetJudge(model)._json("p")
        elif path == "instruments.SufficiencyJudge.judge":
            import instruments
            instruments.SufficiencyJudge(model).judge("q", "a", "h")
        elif path == "extract_claim_graph.extract":
            import extract_claim_graph
            client = model_ids.client(model, timeout=10, max_retries=0)
            out = extract_claim_graph.extract(client, model, "instruction", "chunk")
            with open(result_file, "w") as f:
                json.dump({"extracted": out}, f)
            return
        else:
            raise SystemExit(f"unknown path {path}")
    except Exception as exc:
        with open(result_file, "w") as f:
            json.dump({"failed": model_ids.redact(exc)[:300]}, f)
        raise
    raise SystemExit("the call succeeded against an endpoint that refuses every call")


def run_path(path, variant, base):
    env = {k: v for k, v in os.environ.items() if not k.startswith(("MEMORY_BENCH_", "OPENAI_"))}
    env.update({"OPENAI_API_KEY": FAKE_KEY, "OPENAI_BASE_URL": f"{base}/{variant}/v1",
                "PYTHONDONTWRITEBYTECODE": "1", "HF_DATASETS_OFFLINE": "1", "HF_HUB_OFFLINE": "1"})
    with tempfile.TemporaryDirectory() as tmp:
        result_file = os.path.join(tmp, "result.json")
        proc = subprocess.run([sys.executable, os.path.abspath(__file__), "--drive", path, result_file],
                              cwd=HERE, env=env, capture_output=True, text=True, timeout=120)
        log_file = os.path.join(tmp, "arm.log")  # what vps/runarm.sh tees
        with open(log_file, "w") as f:
            f.write(proc.stdout + proc.stderr)
        with open(log_file) as f:
            log = f.read()
        result = open(result_file).read() if os.path.exists(result_file) else None
    return proc, log, result


def check_paths():
    server = HTTPServer(("127.0.0.1", 0), Stub)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    base = f"http://127.0.0.1:{server.server_port}"
    failures = []
    try:
        for path, (retry_text, raises) in PATHS.items():
            for variant in VARIANTS:
                before = len(Stub.calls)
                proc, log, result = run_path(path, variant, base)
                where = f"{path} [{variant}]"
                calls = len(Stub.calls) - before
                if calls == 0:
                    failures.append(f"{where}: never reached the stub endpoint (exit {proc.returncode}); "
                                    f"stderr tail: {proc.stderr[-300:]!r}")
                    continue
                for channel, text in (("stdout", proc.stdout), ("stderr", proc.stderr), ("log", log),
                                      ("result", result or "")):
                    spots = leaked(text)
                    if spots:
                        failures.append(f"{where}: {channel} carries a fragment of the key at offset(s) "
                                        f"{spots[:5]}")
                if result is None:
                    failures.append(f"{where}: wrote no result file (exit {proc.returncode}); stderr tail: "
                                    f"{proc.stderr[-300:]!r}")
                if retry_text and retry_text not in proc.stdout:
                    failures.append(f"{where}: the retry path did not print {retry_text!r}")
                if raises:
                    if proc.returncode == 0:
                        failures.append(f"{where}: gave up without raising")
                    elif "Traceback" not in proc.stderr:
                        failures.append(f"{where}: died without a traceback, so the escaping exception was "
                                        f"not exercised; stderr tail: {proc.stderr[-300:]!r}")
                    if "[redacted]" not in proc.stderr:
                        failures.append(f"{where}: the traceback shows no redaction")
                elif proc.returncode != 0:
                    failures.append(f"{where}: exit {proc.returncode}; stderr tail: {proc.stderr[-300:]!r}")
                if "[redacted]" not in (proc.stdout + proc.stderr + (result or "")):
                    failures.append(f"{where}: nothing was redacted, so the vendor text never reached the output")
    finally:
        server.shutdown()
    return failures


# ----------------------------------------------------------------------------- the redaction itself
@contextlib.contextmanager
def environ(**values):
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


def check_redact():
    import model_ids

    failures = []

    def expect(condition, message):
        if not condition:
            failures.append(message)

    with tempfile.TemporaryDirectory() as tmp:
        # The key in projects/.env is known to the redaction without being in the environment.
        projects = os.path.join(tmp, "projects")
        start = os.path.join(projects, "memory", "memory-bench", "harness")
        os.makedirs(start)
        env_key = "sk-" + "Hn4Vb8Qw2Zx6Kj9Lp3Rt7Ym5"
        with open(os.path.join(projects, ".env"), "w") as f:
            f.write(f"OPENAI_API_KEY={env_key}\n")
        local_key = "loc4Ld8Mn2Bv6Cx9Zq"
        printed = io.StringIO()
        with contextlib.redirect_stdout(printed), contextlib.redirect_stderr(printed), \
                environ(OPENAI_API_KEY=FAKE_KEY, MEMORY_BENCH_LOCAL_API_KEY=local_key):
            keys = model_ids.configured_keys(start=start)
            expect(set(keys) == {env_key, FAKE_KEY, local_key}, "configured_keys misses a configured key")
            for key in (env_key, FAKE_KEY, local_key):
                for text in (f"x {key} y", f"tail {key[-8:]}.", f"mask {key[:4]}****{key[-4:]}",
                             f"Authorization: Bearer {key}", f"{key[-5:]}"):
                    out = model_ids.redact(text, start=start)
                    expect(not leaked(out, key), f"redact leaves a fragment of a configured key in {out!r}")
                    expect("[redacted]" in out, "redact marks nothing")
            out = model_ids.redact(ValueError(f"bad key {FAKE_KEY}"), start=start)
            expect(out == "bad key [redacted]", f"an exception is redacted as its text: {out!r}")
        expect(printed.getvalue() == "", "configured_keys or redact printed something")
        # Ordinary text passes through, and redacting twice is redacting once. ``start`` is a
        # directory with no projects/.env above it, so only the environment's key is configured.
        with environ(OPENAI_API_KEY=FAKE_KEY, MEMORY_BENCH_LOCAL_API_KEY=None):
            plain = "Error code: 500 - {'error': {'message': 'The server had an error'}} at task-run 12"
            expect(model_ids.redact(plain, start=tmp) == plain, "redact altered text holding no key")
            once = model_ids.redact(f"Bearer {FAKE_KEY} and sk-abc****wxyz", start=tmp)
            expect(model_ids.redact(once, start=tmp) == once, f"redact is not idempotent: {once!r}")
            expect(once == "Bearer [redacted] and [redacted]", f"unexpected redaction {once!r}")
    return failures


# ----------------------------------------------------------------------------- the static rule
def check_static_rule():
    """The rule ``check_hosted_defaults.py`` enforces, on fixtures: a printed, logged or recorded
    exception must pass through ``model_ids.redact``; its type name, a bare re-raise and the
    redacted text are fine."""
    import check_hosted_defaults as hd

    bad = {
        "print": "try:\n    f()\nexcept Exception as exc:\n    print(f'failed ({exc})')\n",
        "record": "try:\n    f()\nexcept Exception as exc:\n    row['failed'] = str(exc)[:300]\n",
        "repr": "try:\n    f()\nexcept Exception as e:\n    print(repr(e))\n",
        "wrapped": "try:\n    f()\nexcept OSError as err:\n    raise RuntimeError(f'cannot: {err}') from err\n",
        "traceback": "import traceback\ntry:\n    f()\nexcept Exception:\n    traceback.print_exc()\n",
        "logging": "try:\n    f()\nexcept Exception:\n    log.exception('x')\n",
    }
    good = {
        "redacted": "try:\n    f()\nexcept Exception as exc:\n    print(f'failed ({model_ids.redact(exc)})')\n",
        "sliced": "try:\n    f()\nexcept Exception as exc:\n    row.update(failed=model_ids.redact(exc)[:300])\n",
        "type name": "try:\n    f()\nexcept Exception as exc:\n    print(type(exc).__name__)\n",
        "isinstance": "try:\n    f()\nexcept Exception as exc:\n    if isinstance(exc, KeyError):\n        pass\n",
        "re-raise": "try:\n    f()\nexcept Exception as exc:\n    raise\n",
        "future": "x = future.exception()\n",
    }
    failures = []
    for label, source in bad.items():
        if not hd.exception_findings(ast.parse(source), "fixture.py"):
            failures.append(f"the static rule misses the {label} case")
    for label, source in good.items():
        found = hd.exception_findings(ast.parse(source), "fixture.py")
        if found:
            failures.append(f"the static rule flags the {label} case: {found}")
    # The Java half: a hosted client's response body is parsed, searched or redacted, nothing else.
    java = {
        '"call failed: HTTP " + response.statusCode() + " " + response.body());': True,
        'response.body().substring(0, 300));': True,
        "var root = mapper.readTree(response.body());": False,
        "return parse(response.body(), expected);": False,
        'if (response.body().contains("maximum input length")) {': False,
        "+ KeyRedaction.redact(response.body(), key));": False,
    }
    for line, flagged in java.items():
        if (len(re.findall(r"\.body\(\)", line)) > len(hd.JAVA_BODY_USES.findall(line))) != flagged:
            failures.append(f"the Java body rule {'misses' if flagged else 'flags'} {line!r}")
    return failures


def main(argv):
    if argv[:1] == ["--drive"]:
        drive(argv[1], argv[2])
        return 0
    failures = check_redact() + check_static_rule() + check_paths()
    for failure in failures:
        print(f"FAIL {failure}")
    if failures:
        print(f"FAIL: {len(failures)} way(s) a failed model call can print part of the API key")
        return 1
    print(f"ok: {len(PATHS)} runner retry paths x {len(VARIANTS)} key formats print no fragment of the key "
          "to stdout, stderr, the log or the result file; redact knows every configured key")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
