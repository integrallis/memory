#!/usr/bin/env python3
"""Self-check (#255, pending an owner decision): no runner reaches a hosted model by default.

The owner rules are local models by default with hosted ones an explicit opt-in (#201), and no
hosted call unless the model is named with its provider prefix. Every runner below defaults its
reader (and some their judge or embedder) to an unprefixed vendor id, so a run started with a key
in the environment and no --model spends on the vendor without anyone having asked for it.

Read from source with ``ast`` so the check needs no key, no network and none of the runners'
dependencies. Until the decision lands this prints what it finds and exits 0; set
``CHECK_PENDING=1`` to run it as the failing test it is.

    python3 check_hosted_defaults.py
"""

import ast
import glob
import os
import sys

PENDING = "#255: whether the protocol runners' hosted reader and judge defaults stay is undecided"

HOSTED_PREFIXES = ("gpt-", "o1-", "o3-", "o4-", "text-embedding-")
OPTIONS = {"--model", "--judge-model", "--hippo-llm", "--hippo-embed"}


def hosted_defaults(path):
    """Each ``add_argument`` in ``path`` whose default is an unprefixed hosted model id."""
    tree = ast.parse(open(path, encoding="utf-8").read(), path)
    found = []
    for node in ast.walk(tree):
        if not (isinstance(node, ast.Call) and getattr(node.func, "attr", "") == "add_argument"):
            continue
        names = [a.value for a in node.args if isinstance(a, ast.Constant)]
        if not OPTIONS.intersection(names):
            continue
        for keyword in node.keywords:
            if (keyword.arg == "default" and isinstance(keyword.value, ast.Constant)
                    and isinstance(keyword.value.value, str)
                    and keyword.value.value.startswith(HOSTED_PREFIXES)):
                found.append(f"{os.path.basename(path)}:{node.lineno} {names[0]} "
                             f"defaults to {keyword.value.value}")
    return found


def main():
    here = os.path.dirname(os.path.abspath(__file__))
    found = []
    for path in sorted(glob.glob(os.path.join(here, "*.py"))):
        if os.path.basename(path) == os.path.basename(__file__):
            continue
        found.extend(hosted_defaults(path))
    for line in found:
        print(line)
    if not found:
        print("ok: no runner defaults to a hosted model")
        return 0
    if os.environ.get("CHECK_PENDING") != "1":
        print(f"SKIPPED ({PENDING}): {len(found)} hosted defaults listed above")
        return 0
    print(f"FAIL: {len(found)} runner options default to a hosted model without an opt-in")
    return 1


if __name__ == "__main__":
    sys.exit(main())
