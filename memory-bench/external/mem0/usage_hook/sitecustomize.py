"""Records every OpenAI response's usage to a JSONL file, without changing any request.

Loaded by Python at start-up when this directory is on PYTHONPATH. Wraps the SDK's chat-completions
create (sync and async) and appends one line per response: wall time, caller tag, model asked and
model served, prompt / cached / completion / reasoning tokens, latency. USAGE_LOG names the file and
USAGE_TAG the process (mem0-server, answerer, ...). Used by the #81 calibration to measure cost
rather than estimate it.

One request change, only when OR_PROVIDER is set (an OpenRouter run): the call is pinned to that
provider with fallbacks off, and OpenRouter is asked to report the billed cost, which is logged with
the provider that served it. Without OR_PROVIDER no request is touched.
"""
import json
import os
import threading
import time

_path = os.environ.get("USAGE_LOG")
_tag = os.environ.get("USAGE_TAG", "")
_lock = threading.Lock()
_or_provider = os.environ.get("OR_PROVIDER")


def _route(kwargs):
    if _or_provider:
        body = dict(kwargs.get("extra_body") or {})
        body.setdefault("provider", {"order": [_or_provider], "allow_fallbacks": False})
        body.setdefault("usage", {"include": True})
        kwargs["extra_body"] = body
    return kwargs


def _record(kwargs, resp, started):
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
            "latency_s": round(time.time() - started, 3),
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
        resp = _sync(self, *args, **kwargs)
        _record(kwargs, resp, started)
        return resp

    async def _acreate(self, *args, **kwargs):
        started = time.time()
        kwargs = _route(kwargs)
        resp = await _async(self, *args, **kwargs)
        _record(kwargs, resp, started)
        return resp

    _c.Completions.create = _create
    _c.AsyncCompletions.create = _acreate
except Exception:
    pass
