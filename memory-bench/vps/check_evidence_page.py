#!/usr/bin/env python3
"""Self-check for the evidence-page generator (#63), regenerate_table.py in
benchmark-results/2026-09-sota-campaign: the docs/ guard catches a hand-typed measurement and lets a
version string, a section number and code through; the reader column reports a missing snapshot as
"not recorded" and names an alias; the E110 flag fires on an alias or a pre-2026-10-31 run; and a
hand edit to a number on the page is a difference the CI comparison sees. No model, no network.

    python3 check_evidence_page.py

The full comparison of docs/evidence.md against its regeneration is the CI step that runs
`regenerate_table.py --check`; this file checks the pure functions it is built from.
"""

import importlib.util
import os
import sys
import tempfile

HERE = os.path.dirname(os.path.abspath(__file__))
SCRIPT = os.path.join(HERE, "..", "..", "benchmark-results", "2026-09-sota-campaign", "regenerate_table.py")


def load():
    spec = importlib.util.spec_from_file_location("regenerate_table", SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def scan(rt, text):
    with tempfile.NamedTemporaryFile("w", suffix=".md", delete=False, encoding="utf-8") as f:
        f.write(text)
    try:
        return [line for _, line in rt.measurement_lines(f.name)]
    finally:
        os.unlink(f.name)


def main():
    rt = load()

    caught = ["judged accuracy 68.07 on the headline cell", "62.79 ± 2.25 (n=3)", "| latency | 13.4 → 7.1 ms |",
              "earns +0.335 on multi-hop", "33% fewer tokens", "a 3.7× speed-up", "recall 0.9960",
              "Graph traversal earns +0.065.", "recall@10 = 1.0000 against exact", "4.1x cost per doubling"]
    for line in caught:
        assert scan(rt, line + "\n") == [line], f"the guard must catch a hand-typed measurement: {line!r}"
    passed = ["`spring-ai-agent-utils` 0.13.0 has no parser", "spring-ai-agent-utils 0.13.0 has no parser",
              "### 2.1 The log is the database", "see §4.3 and section 2.2", "Llama-3.1-8B and Qwen2.5-7B",
              "set `memory.server.floor=0.25` to change it", "issue #63 and E110", "LangChain4j 1.17.x",
              "the 0.13.0 release.",
              "the cutoff is 0.8 in their source <!-- not a measurement -->"]
    for line in passed:
        assert scan(rt, line + "\n") == [], f"the guard must not flag {line!r}"
    assert scan(rt, "```\nscore 68.07 ± 0.42\n```\n") == [], "fenced code is not prose"

    assert rt.readers_cell(["gpt-4o-mini"], [None]) == "not recorded (requested `gpt-4o-mini`, an alias)"
    assert rt.readers_cell(["gpt-4o-mini-2024-07-18"], [None]) == "not recorded (requested `gpt-4o-mini-2024-07-18`)"
    assert rt.readers_cell(["gpt-4o-mini-2024-07-18"], [{"gpt-4o-mini-2024-07-18": 500}]) == "`gpt-4o-mini-2024-07-18`"
    assert rt.readers_cell([], []) == "not recorded"

    assert rt.e110_flag(["gpt-4o-mini"], [None], ["2026-11-01T00:00:00"]), "an alias with no served id is E110"
    assert rt.e110_flag(["gpt-4o-mini-2024-07-18"], [{"x": 1}], ["2026-10-30T23:59:59"]), "before the cutoff is E110"
    assert not rt.e110_flag(["gpt-4o-mini-2024-07-18"], [{"x": 1}], ["2026-10-31T00:00:00"])

    assert rt.set_cell(["abc", "abc"]) == "`abc`"
    assert rt.set_cell(["abc", ""]) == "`abc`; not recorded for some"
    assert rt.set_cell(["", None]) == "not recorded"
    assert rt.dates_cell(["2026-11-01T07:22:35", None]) == "2026-11-01; not recorded for some"
    assert rt.dates_cell([None]) == "not recorded"

    page = rt.evidence_page()
    assert "E110" in page and "2026-10-31" in page and "alias" in page, "the page carries the E110 caveat"
    assert page.startswith("<!-- GENERATED"), "the page says it is generated"
    tampered = page.replace("| 68.07 |", "| 69.07 |", 1)
    assert tampered != page, "the headline cell is on the page, so a hand edit to it is a difference"
    print("check_evidence_page: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
