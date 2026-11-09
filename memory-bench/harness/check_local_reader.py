#!/usr/bin/env python3
"""Self-check: a local model's result records what its endpoint serves.

``model_ids.provenance()`` asks a local model's endpoint ``GET /v1/models`` once and records the
answer under ``served``: for memory-bench's local reader (``LocalReaderServer``) the ModelJars
coordinate, the runtime route and the loaded jars; for any other OpenAI-compatible server, the ids it
lists; for an endpoint that cannot answer, the error, redacted. Under ``MEMORY_BENCH_RESOLVE_ONLY=1``
nothing is asked. A hosted model records no ``served`` block.

A stand-in endpoint on loopback plays the local reader, so the recording is observed, not assumed.
The real reader's contract is tested in Java (``LocalReaderServerTest``) and end to end against a
runner (``LocalReaderHarnessEndToEndTest``). No model, no network.

    python3 check_local_reader.py
"""

import json
import os
import sys
import threading
from http.server import BaseHTTPRequestHandler, HTTPServer

import model_ids

COORDINATE = "org.modeljars.huggingface:ggml-org.qwen3-0.6b-gguf.q4_0:3.0.0-q4_0.1"
READER_BLOCK = {"coordinate": COORDINATE, "kind": "chat", "runtime": "modeljars/java template=chatml",
                "modeljars_jar": "modeljars-0.1.76.jar", "models_runtime_jar": "models-runtime-0.5.12.jar"}


def serve(listing):
    """A loopback endpoint answering GET /v1/models with ``listing``; returns (base_url, server, calls)."""
    calls = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):  # noqa: N802 - the stdlib's name
            calls.append(self.path)
            body = json.dumps(listing).encode()
            self.send_response(200 if self.path == "/v1/models" else 404)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server = HTTPServer(("127.0.0.1", 0), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    return f"http://127.0.0.1:{server.server_address[1]}/v1", server, calls


def resolve(base_url, configured):
    os.environ[model_ids.LOCAL_BASE_URL] = base_url
    model_ids._served.clear()
    model_ids._resolved.clear()
    model_ids._resolved["model"] = model_ids.parse("--model", configured)
    return model_ids.provenance()["model"]


def main():
    os.environ.pop(model_ids.RESOLVE_ONLY, None)

    base, server, calls = serve({"object": "list", "data": [
        {"id": COORDINATE, "object": "model", "owned_by": "modeljars", "modeljars": READER_BLOCK}]})
    try:
        record = resolve(base, "local:" + COORDINATE)
        assert record["route"] == "local" and record["id"] == COORDINATE, record
        served = record["served"]
        assert served["listed"] == [COORDINATE], served
        for key in ("coordinate", "runtime", "modeljars_jar", "models_runtime_jar"):
            assert served[key] == READER_BLOCK[key], (key, served)
        model_ids.provenance()
        assert calls == ["/v1/models"], f"one request per endpoint per process, not {calls}"

        # another model than the one the endpoint serves: the listing is recorded, no reader block
        other = resolve(base, "local:some-other-model")["served"]
        assert other == {"listed": [COORDINATE]}, other

        # resolve-only makes no call and records nothing
        os.environ[model_ids.RESOLVE_ONLY] = "1"
        before = len(calls)
        assert "served" not in resolve(base, "local:" + COORDINATE)
        assert len(calls) == before, "MEMORY_BENCH_RESOLVE_ONLY=1 must not reach the endpoint"
        os.environ.pop(model_ids.RESOLVE_ONLY)
    finally:
        server.shutdown()

    # a third-party OpenAI-compatible server: its ids only
    base, server, _ = serve({"object": "list", "data": [{"id": "qwen3-4b", "object": "model"}]})
    try:
        assert resolve(base, "local:qwen3-4b")["served"] == {"listed": ["qwen3-4b"]}
    finally:
        server.shutdown()

    # an endpoint that cannot answer: the error, recorded and redacted, and no crash
    os.environ[model_ids.LOCAL_API_KEY] = "loc4Ld8Mn2Bv6Cx9Zq-check-local-reader"
    try:
        failed = resolve("http://127.0.0.1:1/v1", "local:" + COORDINATE)["served"]
        assert set(failed) == {"error"} and failed["error"], failed
        assert "Cx9Zq" not in failed["error"] and "loc4Ld8" not in failed["error"], failed
    finally:
        os.environ.pop(model_ids.LOCAL_API_KEY)

    # a hosted model has no endpoint listing to record
    model_ids._resolved.clear()
    model_ids._resolved["model"] = model_ids.parse("--model", "openai:gpt-4o-mini-2024-07-18")
    assert "served" not in model_ids.provenance()["model"]

    print("check_local_reader: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
