"""The rule every hosted model id in this harness obeys: a dated snapshot, never an alias.

Why. The campaign's own frozen build -- its commit, its pins -- rebuilt and re-run seven weeks
later with nothing in it changed scored 60.75 against its September 63.79 (E110). Every arm had
addressed the reader by the alias ``gpt-4o-mini``, and the server's extractor did the same, so
whatever the vendor did to that pointer in between was measured as if it were ours. A cell measured
under an alias cannot be compared with one measured later, and nothing can pin it after the fact.

So an alias is refused where the id enters: at the command line, through ``argparse`` ``type=``
(``option`` below). And the id
the vendor reports back on every response is recorded beside the id that was asked for, because a
pin is a request and the response is the fact.

A dated snapshot ends in a date: ``-YYYY-MM-DD`` as OpenAI writes it (``gpt-4o-mini-2024-07-18``,
``gpt-5-mini-2025-08-07``) or eight digits as some vendors do (``vendor-model-4-5-20250929``). A
provider prefix before a slash (``openai/gpt-4o-2024-08-06``, as routed proxies spell it) is allowed
and the rule applies to the part after it. The check is syntactic on purpose: whether the vendor
serves the id is answered by the first response, whose ``model`` field the runners keep.

The server applies the same rule to ``memory.server.facts.model``, ``rerank.model`` and
``summarizer.model`` (``ModelSnapshots.java``) and reports the response-named ids on ``/config``.
Since #201 those settings default to local ModelJars models, and a hosted one is named with its
provider prefix (``openai:gpt-4o-mini-2024-07-18``); the server reports the unprefixed id as
``factsModel`` and ``hosted`` as ``factsRoute``, and the rule here applies to hosted stages only.

Local first, hosted by name (#255). This module is also the harness's one model resolver, under the
server's rule since #201: local models are the default and a hosted one is an explicit opt-in.

  ``openai:<dated snapshot>``  the hosted endpoint, keyed from ``projects/.env``
  ``local:<id>``               an open model served on an OpenAI-compatible endpoint at
                               ``$MEMORY_BENCH_LOCAL_BASE_URL`` (llama-server, vLLM, TEI, ...), which
                               may not be the vendor's
  anything else                refused, with the prefix named

Our own local endpoint is memory-bench's local reader, a ModelJars model behind
``/v1/chat/completions``, ``/v1/embeddings`` and ``/v1/models`` on 127.0.0.1
(``com.integrallis.memory.bench.reader.LocalReaderServer``)::

    ./gradlew :memory-bench:localReader -PreaderModel=<ModelJars marker coordinate>
    export MEMORY_BENCH_LOCAL_BASE_URL=http://127.0.0.1:8089/v1
    export MEMORY_BENCH_LOCAL_MODEL=local:<ModelJars marker coordinate>

A coordinate holds colons, so the variable carries the ``local:`` prefix. Under it, ``local:<id>``'s
``<id>`` is the marker coordinate; a request naming any other model is a 404, and a request field the
reader does not implement is a 400, never ignored. For every local model a run resolves,
``provenance()`` records what the endpoint's ``/v1/models`` says it serves (``served``): for the local
reader the coordinate, the runtime route (backend and chat template) and the jars that were loaded;
for another server, the ids it lists.

An option left unset resolves to ``local:$MEMORY_BENCH_LOCAL_MODEL`` (``$MEMORY_BENCH_LOCAL_EMBED_MODEL``
for an embedder) or refuses: no runner reaches a hosted model because nobody named one, even with
``OPENAI_API_KEY`` in its environment. Runners take their options with ``type=option(...)`` and
``default=None``, call ``resolve_args`` straight after parsing, build every client with ``client``,
and write ``provenance()`` into their result. ``check_hosted_defaults.py`` fails on code that goes
around this; ``check_model_resolver.py`` runs every runner against it.

``MEMORY_BENCH_RESOLVE_ONLY=1`` makes ``resolve_args`` print what it resolved, as JSON, and exit: a
runner's own resolution, observable without a dataset, a server or a call.
"""

import argparse
import json
import os
import re
import sys
from urllib.parse import urlparse

DATED = re.compile(r".+-(\d{4}-\d{2}-\d{2}|\d{8})$")

RULE = ("must name a dated model snapshot such as gpt-4o-mini-2024-07-18; {id!r} is an alias. "
        "An alias is re-pointed by the vendor without notice, so a number measured under it "
        "cannot be compared with one measured later and cannot be pinned after the fact. Name "
        "the snapshot the alias currently resolves to.")


def is_dated(model_id):
    """Whether ``model_id`` names a dated snapshot under the rule above."""
    if not isinstance(model_id, str):
        return False
    return DATED.match(model_id.rsplit("/", 1)[-1]) is not None


def require_dated(model_id, setting="--model"):
    """Returns ``model_id`` when it is a dated snapshot; raises ``ValueError`` naming the rule."""
    if is_dated(model_id):
        return model_id
    raise ValueError(f"{setting} " + RULE.format(id=model_id))


def dated_snapshot(value):
    """``argparse`` ``type=``: an alias is a usage error that names the rule, not a run."""
    try:
        return require_dated(value, "this option")
    except ValueError as exc:
        raise argparse.ArgumentTypeError(str(exc)) from None


# ----------------------------------------------------------------------------- the resolver (#255)
HOSTED_PREFIX = "openai:"
LOCAL_PREFIX = "local:"
LOCAL_BASE_URL = "MEMORY_BENCH_LOCAL_BASE_URL"
LOCAL_API_KEY = "MEMORY_BENCH_LOCAL_API_KEY"
LOCAL_DEFAULTS = {"chat": "MEMORY_BENCH_LOCAL_MODEL", "embedding": "MEMORY_BENCH_LOCAL_EMBED_MODEL"}
RESOLVE_ONLY = "MEMORY_BENCH_RESOLVE_ONLY"
OPT_IN = ("Local models are the default and hosted models an explicit opt-in (#255; the server's rule "
          "since #201)")

_resolved = {}


class ModelRef(str):
    """A resolved model. The string value is the id the endpoint is asked for, so a runner keeps
    using it as it used the bare id (``model=``, file names, ``reader_model`` in the result); the
    attributes say where it runs and how it was named."""

    def __new__(cls, setting, provider, model_id, configured, base_url=None):
        self = super().__new__(cls, model_id)
        self.setting, self.provider, self.configured, self.base_url = setting, provider, configured, base_url
        return self

    @property
    def local(self):
        return self.provider == "local"

    @property
    def hosted(self):
        return not self.local

    @property
    def route(self):
        return "local" if self.local else "hosted"

    def record(self):
        """What the result file carries for this model."""
        out = {"configured": self.configured, "id": str(self), "route": self.route}
        if self.base_url:
            out["base_url"] = self.base_url
        return out


def _refusal(setting, value, problem):
    return ValueError(f"{setting}={value!r} {problem}. {OPT_IN}: name a hosted model with its prefix, e.g. "
                      f"{HOSTED_PREFIX}gpt-4o-mini-2024-07-18, or a local one as {LOCAL_PREFIX}<id> served at "
                      f"${LOCAL_BASE_URL}. Known prefixes: {HOSTED_PREFIX}, {LOCAL_PREFIX}.")


def _local_base_url(setting, value):
    base = (os.environ.get(LOCAL_BASE_URL) or "").strip()
    if not base:
        raise _refusal(setting, value, f"names a local model but ${LOCAL_BASE_URL} is not set (the "
                                       "OpenAI-compatible endpoint serving it)")
    host = (urlparse(base).hostname or "").lower()
    if host == "openai.com" or host.endswith(".openai.com"):
        raise _refusal(setting, value, f"names a local model but ${LOCAL_BASE_URL} is the hosted endpoint "
                                       f"{base}")
    return base


def parse(setting, value, dated=True):
    """Reads a named model under the rule above; ``dated`` holds a hosted id to a dated snapshot
    (an embedding model, which the vendor does not date, passes ``dated=False``)."""
    text = (value or "").strip()
    if not text:
        raise _refusal(setting, text, "is empty")
    if text.startswith(HOSTED_PREFIX):
        model_id = text[len(HOSTED_PREFIX):].strip()
        if not model_id:
            raise _refusal(setting, text, "names the provider but no model")
        if dated:
            require_dated(model_id, setting)
        return ModelRef(setting, "openai", model_id, text)
    if text.startswith(LOCAL_PREFIX):
        model_id = text[len(LOCAL_PREFIX):].strip()
        if not model_id:
            raise _refusal(setting, text, "names the provider but no model")
        return ModelRef(setting, "local", model_id, text, _local_base_url(setting, text))
    colon = text.find(":")
    if colon > 0 and "/" not in text[:colon]:
        raise _refusal(setting, text, f"names an unknown provider {text[:colon].lower()!r}")
    raise _refusal(setting, text, f"names no provider; if it is a hosted model, write {HOSTED_PREFIX}{text} "
                                  "to opt in")


def option(setting, dated=True):
    """``argparse`` ``type=`` for a model option: a refusal is a usage error naming the rule."""
    def parse_option(value):
        try:
            return parse(setting, value, dated)
        except ValueError as exc:
            raise argparse.ArgumentTypeError(str(exc)) from None
    parse_option.__name__ = "model"
    return parse_option


def resolve(setting, value, role="chat", dated=True):
    """``value`` as named, or with none the configured local model, or a refusal (``SystemExit``)."""
    if isinstance(value, ModelRef):
        return value
    if value is not None:
        try:
            return parse(setting, value, dated)
        except ValueError as exc:
            raise SystemExit(str(exc)) from None
    variable = LOCAL_DEFAULTS[role]
    configured = (os.environ.get(variable) or "").strip()
    if not configured:
        raise SystemExit(
            f"{setting} was not given and no local model is configured. {OPT_IN}: serve an open model on an "
            f"OpenAI-compatible endpoint and set ${LOCAL_BASE_URL} and ${variable} (or pass {setting} "
            f"{LOCAL_PREFIX}<id>), or name a hosted model explicitly, e.g. {setting} "
            f"{HOSTED_PREFIX}gpt-4o-mini-2024-07-18.")
    if not configured.startswith(LOCAL_PREFIX):
        if ":" in configured.split("/", 1)[0]:
            raise SystemExit(f"${variable}={configured!r} is a default and must name a local model: "
                             f"{LOCAL_PREFIX}<id> or a bare <id>, never a hosted one")
        configured = LOCAL_PREFIX + configured
    try:
        return parse(setting, configured, dated)
    except ValueError as exc:
        raise SystemExit(str(exc)) from None


def resolve_args(args, **options):
    """Resolves each named option of a parsed namespace in place: ``dest=(flag, role)`` or
    ``dest=flag``. Prints what it resolved, so the log carries it, and under
    ``MEMORY_BENCH_RESOLVE_ONLY=1`` prints it as JSON and exits. A run resolves once, so what an
    earlier run in the same process resolved is forgotten."""
    _resolved.clear()
    for dest, spec in options.items():
        flag, role = (spec, "chat") if isinstance(spec, str) else spec
        resolved = resolve(flag, getattr(args, dest), role, dated=(role == "chat"))
        setattr(args, dest, resolved)
        _resolved[dest] = resolved
    if os.environ.get(RESOLVE_ONLY) == "1":
        print(json.dumps({dest: r.record() for dest, r in _resolved.items()}))
        sys.exit(0)
    print("[models] " + "  ".join(f"{dest}={r.configured} ({r.route})" for dest, r in _resolved.items()),
          flush=True)
    return provenance()


_served = {}


def served(model):
    """What a local model's endpoint says it serves, from its ``/v1/models``: the ids it lists and,
    when one matches ``model`` and carries a ``modeljars`` block (memory-bench's local reader), that
    block: ``coordinate``, ``runtime``, ``modeljars_jar``, ``models_runtime_jar``. One request per
    endpoint per process; a failure is recorded as ``{"error": ...}``, redacted. ``None`` for a hosted
    model and under ``MEMORY_BENCH_RESOLVE_ONLY=1``, which makes no call."""
    if not isinstance(model, ModelRef) or not model.local or os.environ.get(RESOLVE_ONLY) == "1":
        return None
    base = model.base_url
    if base not in _served:
        try:
            listing = client(model, timeout=10, max_retries=0).models.list()
            _served[base] = [m.to_dict() for m in listing.data]
        except Exception as exc:  # noqa: BLE001 - what the endpoint did is the record
            _served[base] = {"error": redact(exc)[:300]}
    entries = _served[base]
    if isinstance(entries, dict):
        return dict(entries)
    out = {"listed": sorted(str(e.get("id")) for e in entries)}
    for entry in entries:
        if entry.get("id") == str(model) and isinstance(entry.get("modeljars"), dict):
            out.update(entry["modeljars"])
    return out


def provenance():
    """Every model this process resolved, for its result file; a local one also carries what its
    endpoint serves (``served``)."""
    out = {}
    for dest, r in _resolved.items():
        out[dest] = r.record()
        endpoint = served(r)
        if endpoint is not None:
            out[dest]["served"] = endpoint
    return out


def ref(value, setting="model"):
    """``value`` as a ModelRef; a plain string is parsed, so a bare id is refused here too."""
    return value if isinstance(value, ModelRef) else parse(setting, value)


def hosted_key(start=None):
    """The hosted API key: ``OPENAI_API_KEY`` from the nearest ``projects/.env`` above ``start`` (this
    file by default), or, where there is none (a bench box, whose launcher copies that same key in),
    from the environment. Never printed, and never part of a refusal."""
    here = os.path.abspath(start or os.path.dirname(os.path.abspath(__file__)))
    while True:
        if os.path.basename(here) == "projects" and os.path.isfile(os.path.join(here, ".env")):
            with open(os.path.join(here, ".env"), encoding="utf-8") as f:
                for line in f:
                    name, _, value = line.strip().partition("=")
                    if name.strip() == "OPENAI_API_KEY" and value.strip().strip("\"'"):
                        return value.strip().strip("\"'")
            break
        parent = os.path.dirname(here)
        if parent == here:
            break
        here = parent
    key = (os.environ.get("OPENAI_API_KEY") or "").strip()
    if key:
        return key
    raise SystemExit("a hosted model was named but no OPENAI_API_KEY was found in projects/.env or the "
                     "environment")


# ----------------------------------------------------------------------------- key redaction
# Keys are never printed, not even partially. A refused call's exception carries whatever the
# endpoint answered, and that can hold the key: a masked tail (``sk-****abcd``), a masked prefix and
# tail, the whole key, an echoed request header ``Bearer <key>``. Every exception a runner prints,
# logs or writes into a result passes through ``redact`` (``check_hosted_defaults.py`` fails on one
# that does not), and once a model client exists the interpreter's last-resort traceback does too
# (``client`` installs the hooks). ``check_key_redaction.py`` drives every runner's retry path
# against an endpoint that answers with each of those formats.
REDACTED = "[redacted]"
_SECRET_KEY = re.compile(r"(?<![A-Za-z0-9])sk-[A-Za-z0-9_*\-]+")
# A local proxy's routing token (``local-cr-<scope>``, ``RecordedCantorModel``), masks included.
_ROUTING_TOKEN = re.compile(r"(?<![A-Za-z0-9])local-cr-[A-Za-z0-9*][A-Za-z0-9*._:\-]*")
_BEARER = re.compile(r"(?i)\b(Bearer\s+)(?!\[redacted\])[^\s'\",;}\]]+")
_WINDOW = 4  # the shortest fragment of a configured key that is redacted where it stands alone
_EDGE = 8  # the characters at either end of a key, which masked displays show


def configured_keys(start=None):
    """Every key this process may send: the hosted key (``projects/.env`` above ``start``, else the
    environment), ``OPENAI_API_KEY`` as set, and the local endpoint's key. Read, never printed."""
    keys = []
    try:
        keys.append(hosted_key(start))
    except SystemExit:
        pass
    for variable in ("OPENAI_API_KEY", LOCAL_API_KEY):
        keys.append((os.environ.get(variable) or "").strip())
    return list(dict.fromkeys(k for k in keys if len(k) >= _WINDOW))


def _key_pattern(key):
    """The whole key, and every fragment of ``_WINDOW`` characters or more of its last ``_EDGE``
    characters (and of its first ``_EDGE`` when it does not start with ``sk-``, which the
    ``_SECRET_KEY`` pattern already covers), longest first."""
    parts = {key}
    if len(key) >= 3 * _WINDOW:
        edges = [key[-_EDGE:]] + ([] if key.startswith("sk-") else [key[:_EDGE]])
        for edge in edges:
            for size in range(_WINDOW, len(edge) + 1):
                parts.update(edge[i:i + size] for i in range(len(edge) - size + 1))
    return re.compile("|".join(re.escape(p) for p in sorted(parts, key=len, reverse=True)))


def redact(value, start=None):
    """``value`` (an exception or any text) as printable text: ``sk-`` keys and masks, local proxy
    routing tokens (``local-cr-...``), ``Bearer`` tokens, every configured key, and any fragment of a configured key's ends replaced by
    ``[redacted]``. Idempotent. Every exception printed, logged or recorded goes through here."""
    # An exception's notes (a cleanup failure attached to the error that started it, #390) are part
    # of what it says: dropping them here would hide them from every status file and exit message.
    text = value if isinstance(value, str) else "\n".join([str(value), *getattr(value, "__notes__", ())])
    # Every pattern matches the original text and the matched spans are merged before any is
    # replaced. Replacing one pattern's matches before the next ran let a configured-key fragment
    # inside an ``sk-`` key cut that key short, so its tail survived the ``sk-`` pattern.
    spans = [m.span() for pattern in [*map(_key_pattern, configured_keys(start)), _SECRET_KEY, _ROUTING_TOKEN]
             for m in pattern.finditer(text) if m.end() > m.start()]
    spans += [(m.end(1), m.end()) for m in _BEARER.finditer(text)]
    merged = []
    for begin, end in sorted(spans):
        if merged and begin <= merged[-1][1]:
            merged[-1][1] = max(merged[-1][1], end)
        else:
            merged.append([begin, end])
    parts, position = [], 0
    for begin, end in merged:
        parts += [text[position:begin], REDACTED]
        position = end
    return "".join(parts) + text[position:]


def _install_redacting_hooks():
    """Routes the interpreter's own traceback printing, for the main thread and any other, through
    ``redact``: a run that dies on a refused call prints the exception text one last time there."""
    import threading
    import traceback

    if getattr(sys.excepthook, "redacts", False):
        return

    def excepthook(kind, value, tb):
        sys.stderr.write(redact("".join(traceback.format_exception(kind, value, tb))))
        sys.stderr.flush()

    def thread_excepthook(args):
        if args.exc_type is SystemExit:
            return
        name = getattr(args.thread, "name", "?")
        sys.stderr.write(redact(f"Exception in thread {name}:\n" + "".join(
            traceback.format_exception(args.exc_type, args.exc_value, args.exc_traceback))))
        sys.stderr.flush()

    excepthook.redacts = True
    sys.excepthook = excepthook
    threading.excepthook = thread_excepthook


def client(model, **kwargs):
    """The OpenAI-compatible client for ``model``'s route: its local endpoint, or the hosted one with
    the hosted key. The only place in the harness a model client is built; from here on an uncaught
    exception's traceback is redacted."""
    from openai import OpenAI
    model = ref(model)
    _install_redacting_hooks()
    if model.local:
        return OpenAI(base_url=model.base_url, api_key=os.environ.get(LOCAL_API_KEY) or "local", **kwargs)
    return OpenAI(api_key=hosted_key(), **kwargs)


def is_reasoning(model):
    """A hosted reasoning model (gpt-5, o1, o3, o4): it rejects ``temperature`` and ``max_tokens``."""
    if isinstance(model, ModelRef) and model.local:
        return False
    return str(model).rsplit("/", 1)[-1].startswith(("gpt-5", "o1", "o3", "o4"))


def served_as_asked(model, served):
    """Whether a response's ``model`` field matches the request. A hosted snapshot must come back
    under its own name; a local endpoint names what it loaded however it likes (a file, an alias), and
    the configuration that chose it is what the result records."""
    return served == str(model) or (isinstance(model, ModelRef) and model.local)


def protocol_pin(model, pinned, label):
    """Records whether ``model`` is the benchmark's own pinned ``label``, and says so loudly when not: a
    number judged by another model is a protocol deviation, never a published-protocol score."""
    matches = str(model) == pinned and not (isinstance(model, ModelRef) and model.local)
    if not matches:
        print(f"!!! PROTOCOL DEVIATION: {label} is {getattr(model, 'configured', model)}, not the benchmark's "
              f"pinned {HOSTED_PREFIX}{pinned}. This number is not comparable to published-protocol scores.",
              flush=True)
    return {"pinned": pinned, "matches": matches}
