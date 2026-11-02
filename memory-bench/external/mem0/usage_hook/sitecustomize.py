"""Records every OpenAI response's usage to a JSONL file, without changing any request.

Loaded by Python at start-up when this directory is on PYTHONPATH. Wraps the SDK's chat-completions
create (sync and async) and appends one line per response: wall time, caller tag, model asked and
model served, prompt / cached / completion / reasoning tokens, latency. USAGE_LOG names the file and
USAGE_TAG the process (mem0-server, answerer, ...). Used by the #81 calibration to measure cost
rather than estimate it.

One request change, only when OR_PROVIDER is set (an OpenRouter run): the call is pinned to that
provider with fallbacks off, and OpenRouter is asked to report the billed cost, which is logged with
the provider that served it. Without OR_PROVIDER no request is touched.

Transient failures (HTTP 429, 5xx, connection errors) are retried with backoff up to RETRY_MAX times
(default 8) before the error reaches the caller, because mem0's add() turns an extraction error into
a silent empty result; every retry is counted in the log row ("retries").
"""
import json
import os
import threading
import time

_path = os.environ.get("USAGE_LOG")
_tag = os.environ.get("USAGE_TAG", "")
_lock = threading.Lock()
_or_provider = os.environ.get("OR_PROVIDER")
_retry_max = int(os.environ.get("RETRY_MAX", "8"))


def _transient(exc):
    code = getattr(exc, "status_code", None)
    if code is not None:
        return code == 429 or code >= 500
    return type(exc).__name__ in ("APIConnectionError", "APITimeoutError")


def _route(kwargs):
    if _or_provider:
        body = dict(kwargs.get("extra_body") or {})
        # OR_PROVIDER is one host or a comma-separated preference order; only the listed hosts may serve,
        # and OR_QUANT (optional) restricts them to one quantisation class
        route = {"order": [p.strip() for p in _or_provider.split(",") if p.strip()], "allow_fallbacks": False}
        if os.environ.get("OR_QUANT"):
            route["quantizations"] = [os.environ["OR_QUANT"]]
        body.setdefault("provider", route)
        body.setdefault("usage", {"include": True})
        kwargs["extra_body"] = body
    return kwargs


def _record(kwargs, resp, started, retries=0):
    if not _path:
        return
    try:
        u = getattr(resp, "usage", None)
        ptd = getattr(u, "prompt_tokens_details", None)
        ctd = getattr(u, "completion_tokens_details", None)
        row = {
            "t": round(time.time(), 3), "tag": _tag, "model_asked": kwargs.get("model"),
            "model_served": getattr(resp, "model", None),
            "prompt": getattr(u, "prompt_tokens", None), "cached": getattr(ptd, "cached_tokens", None),
            "completion": getattr(u, "completion_tokens", None), "reasoning": getattr(ctd, "reasoning_tokens", None),
            "latency_s": round(time.time() - started, 3), "retries": retries,
        }
        extra = getattr(resp, "model_extra", None) or {}
        if extra.get("provider"):
            row["provider"] = extra["provider"]
        uextra = getattr(u, "model_extra", None) or {}
        if "cost" in uextra:
            row["cost_usd"] = uextra["cost"]
        with _lock, open(_path, "a") as f:
            f.write(json.dumps(row) + "\n")
    except Exception:
        pass


try:
    from openai.resources.chat import completions as _c

    _sync = _c.Completions.create
    _async = _c.AsyncCompletions.create

    def _create(self, *args, **kwargs):
        started = time.time()
        kwargs = _route(kwargs)
        for attempt in range(_retry_max + 1):
            try:
                resp = _sync(self, *args, **kwargs)
                break
            except Exception as exc:
                if attempt == _retry_max or not _transient(exc):
                    raise
                time.sleep(min(60, 2 ** (attempt + 1)))
        _record(kwargs, resp, started, attempt)
        return resp

    async def _acreate(self, *args, **kwargs):
        started = time.time()
        kwargs = _route(kwargs)
        import asyncio
        for attempt in range(_retry_max + 1):
            try:
                resp = await _async(self, *args, **kwargs)
                break
            except Exception as exc:
                if attempt == _retry_max or not _transient(exc):
                    raise
                await asyncio.sleep(min(60, 2 ** (attempt + 1)))
        _record(kwargs, resp, started, attempt)
        return resp

    _c.Completions.create = _create
    _c.AsyncCompletions.create = _acreate
except Exception:
    pass
