"""The rule every hosted model id in this harness obeys: a dated snapshot, never an alias.

Why. The campaign's own frozen build -- its commit, its pins -- rebuilt and re-run seven weeks
later with nothing in it changed scored 60.75 against its September 63.79 (E110). Every arm had
addressed the reader by the alias ``gpt-4o-mini``, and the server's extractor did the same, so
whatever the vendor did to that pointer in between was measured as if it were ours. A cell measured
under an alias cannot be compared with one measured later, and nothing can pin it after the fact.

So an alias is refused where the id enters: at the command line, through ``argparse`` ``type=``,
which also validates the defaults (argparse parses a string default as if it were typed). And the id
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
"""

import argparse
import re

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
