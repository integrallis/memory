#!/usr/bin/env python3
"""Self-check (#255): no benchmark entry point reaches a hosted model unless it is named, prefixed.

The owner rules: local models are the default, hosted ones an explicit opt-in named with the
provider prefix (``openai:gpt-4o-mini-2024-07-18``), which is the server's rule since #201. Every
harness runner resolves its reader, judge, extractor and embedder through ``model_ids.resolve`` and
builds its client through ``model_ids.client``; this check fails when code anywhere a benchmark is
launched from goes around that:

  option      a model option (``--model``, ``--judge-model``, ``--hippo-embed``, ...) whose default is
              not None. The resolver supplies the default, and it is local or a refusal.
  client      a hosted client (``OpenAI(...)``) or the hosted endpoint built outside model_ids.py.
  hard-coded  a hosted model id written into a model-selecting position: an assignment to a model
              name, a ``model=`` keyword, a ``"model"`` key, a Java string literal.
  launch      a run script, arm or launcher naming a hosted model without the ``openai:`` prefix,
              or invoking a runner with no model at all.
  key         a print or echo of an API key.
  exception   a caught exception printed, logged or recorded without ``model_ids.redact``: a refused
              model call's exception can carry the key (a masked tail, the whole key, a Bearer
              header), and keys are never printed, not even partially. ``traceback.print_exc()`` and
              a logger's ``exception``/``exc_info`` count too. ``check_key_redaction.py`` drives the
              runners' retry paths against an endpoint that answers with the key. On the Java side,
              a hosted client (a class reading ``OPENAI_API_KEY``) may only parse, search or
              ``KeyRedaction.redact`` a response body.

Read from source (``ast`` for Python, text for Java, shell and JSON), so it needs no key, no network
and none of the runners' dependencies.

    python3 check_hosted_defaults.py            # the check; exits 1 on any finding
    python3 check_hosted_defaults.py --inventory  # every entry point and how it picks its model
"""

import ast
import glob
import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "..", ".."))

HOSTED_ID = re.compile(r"^(?:openai/)?(?:gpt-|chatgpt-|o[1-9](?:-|$)|text-embedding-|davinci|babbage)")
MODEL_OPTION = re.compile(r"^--(?:[a-z0-9]+-)*(?:model|judge|llm|embed|embedder|reader|extractor|summari[sz]er)$")
MODEL_NAME = re.compile(r"(?:^|_)(?:model|judge|reader|embed|embedder|llm|extractor|summari[sz]er)(?:_|$)", re.I)
MODEL_KEYWORDS = {"model", "llm_name", "llm_model_name", "embedding_model_name", "judge_model"}
CLIENTS = {"OpenAI", "AsyncOpenAI", "AzureOpenAI", "AsyncAzureOpenAI"}
KEY_NAMES = {"api_key", "KEY", "API_KEY", "OPENAI_API_KEY", "openai_key"}

# Python that may name hosted ids: the resolver itself, the protocol records (what a benchmark
# publishes, read and checked against upstream, never used to pick a model), and the self-checks'
# fixtures.
RESOLVER = "memory-bench/harness/model_ids.py"
PROTOCOL_RECORDS = {"memory-bench/harness/lme_protocol.py", "memory-bench/harness/locomo_protocol.py",
                    "memory-bench/harness/beam_protocol.py"}
# Parameters that name a tokenizer, not a model that is called: MemoryAgentBench's own chunker takes
# its tiktoken encoding by model name, and that copy is kept verbatim.
TOKENIZER_PARAMS = {("memory-bench/harness/run_memory_bench.py", "chunk_text_into_sentences", "model_name")}
JAVA_RESOLVER = "memory-bench/src/main/java/com/integrallis/memory/bench/BenchModels.java"

# The runners a script may launch, and the model options each one needs on its command line. A
# launch with none of them refuses at runtime unless a local model is configured, so a committed run
# script that relied on the old hosted default has to say what it ran.
RUNNER_OPTIONS = {
    "run_memory_bench.py": ("--model",), "run_longmemeval.py": ("--model", "--judge-model"),
    "run_locomo.py": ("--model", "--judge-model"), "run_beam.py": ("--model", "--judge-model"),
    "run_longsession.py": ("--model", "--judge-model"), "run_longcontext.py": ("--model",),
    "run_hipporag.py": ("--model", "--hippo-llm", "--hippo-embed"), "preflight.py": ("--model",),
    "reader_recovery.py": ("--model",), "record_size_answers.py": ("--model",),
    "icl_semantic.py": ("--model",), "judge_lru.py": ("--judge-model",),
    "extract_claim_graph.py": ("--model",), "hippo_arm.py": ("--model", "--embedder"),
}


def rel(path):
    return os.path.relpath(path, REPO).replace(os.sep, "/")


def hosted(value):
    return isinstance(value, str) and HOSTED_ID.match(value) is not None


def python_files():
    patterns = ("memory-bench/harness/*.py", "memory-bench/vps/*.py", "memory-bench/external/**/*.py",
                "benchmark-results/**/*.py")
    seen = set()
    for pattern in patterns:
        for path in sorted(glob.glob(os.path.join(REPO, pattern), recursive=True)):
            if path not in seen and "/locomo_upstream/" not in path and "/longmemeval_upstream/" not in path:
                seen.add(path)
                yield path


def live(path):
    """The harness that runs today, as opposed to a script committed beside a historical record."""
    return rel(path).startswith(("memory-bench/harness/", "memory-bench/vps/"))


def option_names(call):
    return [a.value for a in call.args if isinstance(a, ast.Constant) and isinstance(a.value, str)]


def target_names(node):
    if isinstance(node, ast.Name):
        return [node.id]
    if isinstance(node, ast.Attribute):
        return [node.attr]
    if isinstance(node, (ast.Tuple, ast.List)):
        return [n for e in node.elts for n in target_names(e)]
    return []


def mentions_key(node):
    for sub in ast.walk(node):
        if isinstance(sub, ast.Name) and sub.id in KEY_NAMES:
            return True
        if isinstance(sub, ast.Constant) and sub.value == "OPENAI_API_KEY":
            # os.environ["OPENAI_API_KEY"] or .get("OPENAI_API_KEY") inside the printed expression;
            # a message that merely names the variable is a JoinedStr/Constant at top level instead
            return not isinstance(node, ast.Constant)
    return False


TRACEBACK_PRINTERS = {"print_exc", "format_exc", "print_exception", "format_exception", "print_tb",
                      "format_tb", "print_last"}
LOGGERS = {"log", "logger", "logging", "LOG", "LOGGER", "_log", "_logger"}


def _is_redact(node):
    func = node.func if isinstance(node, ast.Call) else None
    return func is not None and (getattr(func, "id", None) == "redact" or getattr(func, "attr", None) == "redact")


def exception_findings(tree, name):
    """An exception printed, logged or recorded without ``model_ids.redact``: a refused model call's
    exception can carry the key (a masked tail, the whole key, a Bearer header). Within an ``except
    ... as e`` body every use of ``e`` must sit inside a ``redact(...)`` call, unless it is only
    ``type(e)``, ``isinstance(e, ...)`` or re-raised (``raise e`` / ``from e``, whose traceback
    ``model_ids.client``'s hook redacts). ``traceback.print_exc()`` and friends, and a logger's
    ``exception``/``exc_info``, print the exception without naming it and are refused unless
    redacted."""
    parents = {child: parent for parent in ast.walk(tree) for child in ast.iter_child_nodes(parent)}

    def redacted(node):
        while node in parents:
            node = parents[node]
            if _is_redact(node):
                return True
        return False

    found = []
    for handler in ast.walk(tree):
        if not (isinstance(handler, ast.ExceptHandler) and handler.name):
            continue
        for stmt in handler.body:
            for node in ast.walk(stmt):
                if not (isinstance(node, ast.Name) and node.id == handler.name and isinstance(node.ctx, ast.Load)):
                    continue
                parent = parents.get(node)
                if isinstance(parent, ast.Call) and getattr(parent.func, "id", None) in ("type", "isinstance") \
                        and parent.args and parent.args[0] is node:
                    continue
                if isinstance(parent, ast.Raise) and node in (parent.exc, parent.cause):
                    continue
                if redacted(node):
                    continue
                found.append(("exception", f"{name}:{node.lineno} uses the caught exception {handler.name!r} "
                                           "without model_ids.redact"))
    for node in ast.walk(tree):
        if not isinstance(node, ast.Call) or redacted(node):
            continue
        func = node.func
        owner = getattr(func, "value", None)
        owner = getattr(owner, "id", None)
        attr = getattr(func, "attr", None)
        if owner == "traceback" and attr in TRACEBACK_PRINTERS:
            found.append(("exception", f"{name}:{node.lineno} traceback.{attr}() prints an exception without "
                                       "model_ids.redact"))
        elif owner in LOGGERS and (attr == "exception" or any(kw.arg == "exc_info" for kw in node.keywords)):
            found.append(("exception", f"{name}:{node.lineno} {owner}.{attr}() logs an exception without "
                                       "model_ids.redact"))
    return found


def python_findings(path):
    name = rel(path)
    tree = ast.parse(open(path, encoding="utf-8").read(), path)
    is_check = os.path.basename(path).startswith("check_")
    found = []
    # The self-checks and their pytest counterparts report on their own fixtures, never on a model call.
    if live(path) and not is_check and not os.path.basename(path).startswith("test_") and name != RESOLVER:
        found.extend(exception_findings(tree, name))
    for node in ast.walk(tree):
        if isinstance(node, ast.Call):
            func = node.func
            fname = func.attr if isinstance(func, ast.Attribute) else getattr(func, "id", "")
            if fname == "add_argument" and any(MODEL_OPTION.match(o) for o in option_names(node)):
                for kw in node.keywords:
                    if kw.arg != "default":
                        continue
                    if isinstance(kw.value, ast.Constant):
                        value = kw.value.value
                        if hosted(value) or (isinstance(value, str) and value.startswith("openai:")):
                            found.append(("option", f"{name}:{node.lineno} {option_names(node)[0]} "
                                                    f"defaults to {value}"))
                    else:  # computed: it cannot be shown to be local from source, so it is refused
                        found.append(("option", f"{name}:{node.lineno} {option_names(node)[0]} "
                                                f"defaults to {ast.unparse(kw.value)}"))
            if fname in CLIENTS and name != RESOLVER and live(path) and not is_check:
                found.append(("client", f"{name}:{node.lineno} builds {fname}(...) outside model_ids.client"))
            if fname in ("print", "write", "info", "warning", "error", "debug", "exception") and name != RESOLVER:
                if any(mentions_key(a) for a in node.args):
                    found.append(("key", f"{name}:{node.lineno} prints an expression holding an API key"))
            if name not in PROTOCOL_RECORDS and name != RESOLVER and not is_check:
                for kw in node.keywords:
                    if kw.arg in MODEL_KEYWORDS and isinstance(kw.value, ast.Constant) and hosted(kw.value.value):
                        found.append(("hard-coded", f"{name}:{node.lineno} {kw.arg}={kw.value.value!r}"))
        elif isinstance(node, ast.Constant) and isinstance(node.value, str) and "api.openai.com" in node.value:
            if name != RESOLVER and live(path) and not is_check:
                found.append(("client", f"{name}:{node.lineno} names the hosted endpoint outside model_ids.client"))
        if name in PROTOCOL_RECORDS or name == RESOLVER or is_check:
            continue
        if isinstance(node, (ast.Assign, ast.AnnAssign)):
            targets = node.targets if isinstance(node, ast.Assign) else [node.target]
            value = node.value
            if isinstance(value, ast.Constant) and hosted(value.value):
                for t in targets:
                    for n in target_names(t):
                        if MODEL_NAME.search(n):
                            found.append(("hard-coded", f"{name}:{node.lineno} {n} = {value.value!r}"))
        elif isinstance(node, ast.Dict):
            for k, v in zip(node.keys, node.values):
                if (isinstance(k, ast.Constant) and k.value in MODEL_KEYWORDS
                        and isinstance(v, ast.Constant) and hosted(v.value)):
                    found.append(("hard-coded", f"{name}:{node.lineno} {{{k.value!r}: {v.value!r}}}"))
        elif isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)):
            args = node.args.args[len(node.args.args) - len(node.args.defaults):]
            for a, d in zip(args, node.args.defaults):
                if (name, node.name, a.arg) in TOKENIZER_PARAMS:
                    continue
                if MODEL_NAME.search(a.arg) and isinstance(d, ast.Constant) and hosted(d.value):
                    found.append(("hard-coded", f"{name}:{node.lineno} {node.name}({a.arg}={d.value!r})"))
    return found


JAVA_STRING = re.compile(r'"((?:[^"\\]|\\.)*)"')


def strip_java_comments(text):
    text = re.sub(r"/\*.*?\*/", lambda m: "\n" * m.group(0).count("\n"), text, flags=re.S)
    return re.sub(r"//[^\n]*", "", text)


def java_findings():
    found = []
    for path in sorted(glob.glob(os.path.join(REPO, "memory-bench/src/main/java/**/*.java"), recursive=True)):
        name = rel(path)
        if name == JAVA_RESOLVER:
            continue
        for lineno, line in enumerate(strip_java_comments(open(path, encoding="utf-8").read()).splitlines(), 1):
            for literal in JAVA_STRING.findall(line):
                if hosted(literal):
                    found.append(("hard-coded", f"{name}:{lineno} string literal {literal!r}"))
    return found


# A hosted client's response body is parsed, searched, or redacted before it goes anywhere else: a
# refusal's body can carry the key, and an exception message built from it reaches the server log.
JAVA_BODY_USES = re.compile(r"(?:readTree|parse)\(\s*response\.body\(\)|response\.body\(\)\.contains\(|"
                            r"KeyRedaction\.redact\(\s*response\.body\(\)")


def java_body_findings():
    """A Java hosted client (one that reads ``OPENAI_API_KEY``) using a response body other than to
    parse it, search it, or pass it through ``KeyRedaction.redact``."""
    found = []
    for path in sorted(glob.glob(os.path.join(REPO, "memory-*/src/main/java/**/*.java"), recursive=True)):
        text = strip_java_comments(open(path, encoding="utf-8").read())
        if "OPENAI_API_KEY" not in text:
            continue
        for lineno, line in enumerate(text.splitlines(), 1):
            uses = len(re.findall(r"\.body\(\)", line))
            if uses > len(JAVA_BODY_USES.findall(line)):
                found.append(("exception", f"{rel(path)}:{lineno} uses a hosted response body without "
                                           "KeyRedaction.redact"))
    return found


SHELL_MODEL = re.compile(r"(--(?:[a-z0-9]+-)*(?:model|judge|llm|embed|embedder)|-Dmemory\.bench\.model)[ =]+[\"']?([^\s\"'\\]+)")


def logical_lines(text):
    """Shell lines with backslash continuations joined, numbered by their first physical line."""
    out, buf, start = [], "", None
    for lineno, line in enumerate(text.splitlines(), 1):
        if start is None:
            start = lineno
        if line.rstrip().endswith("\\"):
            buf += line.rstrip()[:-1] + " "
            continue
        out.append((start, buf + line))
        buf, start = "", None
    if buf:
        out.append((start, buf))
    return out


def shell_files():
    for pattern in ("memory-bench/vps/*.sh", "memory-bench/external/**/*.sh", "benchmark-results/**/*.sh"):
        yield from sorted(glob.glob(os.path.join(REPO, pattern), recursive=True))


def shell_findings(path):
    name = rel(path)
    text = open(path, encoding="utf-8").read()
    found = []
    for lineno, line in logical_lines(text):
        code = line.split(" #", 1)[0] if not line.lstrip().startswith("#") else ""
        for flag, value in SHELL_MODEL.findall(code):
            if hosted(value):
                found.append(("launch", f"{name}:{lineno} {flag} {value} names a hosted model without openai:"))
        for runner, options in RUNNER_OPTIONS.items():
            if re.search(rf"(?:^|[\s/]){re.escape(runner)}(?:\s|$)", code):
                missing = [o for o in options if not re.search(rf"{re.escape(o)}[ =]", code)]
                if missing:
                    found.append(("launch", f"{name}:{lineno} runs {runner} without {', '.join(missing)}"))
        if re.search(r"\b(?:echo|printf)\b[^|;]*\$\{?OPENAI_API_KEY", code):
            found.append(("key", f"{name}:{lineno} echoes OPENAI_API_KEY"))
    if "OPENAI_API_KEY" in text and re.search(r"^\s*set\s+-[a-z]*x", text, re.M):
        found.append(("key", f"{name}: traces commands (set -x) in a script that handles OPENAI_API_KEY"))
    return found


def arm_findings():
    found = []
    for path in sorted(glob.glob(os.path.join(REPO, "memory-bench/vps/arms/*.json"))):
        harness = json.load(open(path, encoding="utf-8")).get("harness", [])
        for i, token in enumerate(harness[:-1]):
            if MODEL_OPTION.match(token) and hosted(harness[i + 1]):
                found.append(("launch", f"{rel(path)} {token} {harness[i + 1]} names a hosted model without openai:"))
    return found


def mem0_findings():
    """The mem0 calibration server picks its extraction model from a config file. Launching it is a
    hosted call, so the launcher must be told so with the prefixed model, as any runner is."""
    found = []
    for path in sorted(glob.glob(os.path.join(REPO, "memory-bench/external/mem0/*.sh"))):
        text = open(path, encoding="utf-8").read()
        starts = any(re.search(r"\bserve\.py\b", line) and not line.lstrip().startswith("#")
                     for line in text.splitlines())
        if starts and "MEM0_LLM" not in text:
            found.append(("launch", f"{rel(path)} starts mem0's server on a hosted extraction model "
                                    "without an openai: opt-in (MEM0_LLM)"))
    return found


def findings():
    found = []
    for path in python_files():
        found.extend(python_findings(path))
    found.extend(java_findings())
    found.extend(java_body_findings())
    for path in shell_files():
        found.extend(shell_findings(path))
    found.extend(arm_findings())
    found.extend(mem0_findings())
    return found


def main(argv):
    found = findings()
    if "--inventory" in argv:
        for kind, line in found:
            print(f"{kind:10s} {line}")
        return 0
    for kind, line in found:
        print(f"FAIL [{kind}] {line}")
    if found:
        print(f"FAIL: {len(found)} place(s) reach a hosted model without the openai: opt-in, print a key, or "
              "print an exception without model_ids.redact (#255; every runner resolves its models through "
              "model_ids.resolve and redacts every exception it prints)")
        return 1
    print("ok: no benchmark entry point defaults to a hosted model, builds a hosted client outside "
          "model_ids, prints a key, or prints an exception without model_ids.redact")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
