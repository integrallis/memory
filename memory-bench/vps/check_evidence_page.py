#!/usr/bin/env python3
"""Self-check for the evidence-page generator (#63), regenerate_table.py in
benchmark-results/2026-09-sota-campaign: the docs/ guard catches a hand-typed measurement and lets a
version string, a section number and code through; the reader column reports a missing snapshot as
"not recorded" and names an alias; the E110 flag fires on an alias or a pre-2026-10-31 run; and a
hand edit to a number on the page is a difference the CI comparison sees; and rows judged off the
benchmark's hosted pin (#318) render in their own labelled table, never pooled with protocol rows.
No model, no network.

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


def fixture_replicate(label, score, deviation):
    """A replicate as summarize_replicates.summarise_replicate returns it, judged on or off the pin."""
    return {"label": label, "dir": label, "box_type": "ccx33", "jar_sha256": "a" * 64, "commit": "c0ffee",
            "status": "ok", "split": "s", "score": score, "secondary": score, "metric": "judged acc",
            "secondary_metric": "task-avg", "per_sample": {}, "questions": 500, "prompt": "bench",
            "reader_model": "gpt-4o-mini-2024-07-18", "reader_models_resolved": {"gpt-4o-mini-2024-07-18": 500},
            "timestamp": "2026-11-09T00:00:00", "cost": {},
            "judge_deviation": deviation,
            "judge_configured": "local:qwen3-1.7b" if deviation else "openai:gpt-4o-2024-08-06",
            "judge_protocol": {"pinned": "gpt-4o-2024-08-06", "matches": not deviation}}


def check_protocol_deviations(rt):
    """#318: rows judged off the benchmark's hosted pin render in their own labelled table, on the evidence
    page and in the README block; a floor never crosses between them; and pooling them is refused."""
    def cell(source, arm, deviation, score):
        reps = [fixture_replicate(f"{arm}-r{i}", score + i, deviation) for i in range(3)]
        return rt.cell_from_replicates(source, arm, "LongMemEval-S", 3, reps)

    protocol = cell("benchmark-results/fx-protocol/replicates.json", "fx-protocol-arm", False, 60.0)
    deviating = cell("benchmark-results/fx-local-judge/replicates.json", "fx-local-judge-arm", True, 80.0)
    floor = cell("benchmark-results/fx-floor-local/replicates.json", "fx-floor", True, 30.0)
    assert not protocol["deviation"] and deviating["deviation"]
    assert deviating["judge"] == "`local:qwen3-1.7b`" and deviating["judge_pin"] == "`gpt-4o-2024-08-06`"

    try:
        rt.cell_from_replicates("x", "mixed", "LongMemEval-S", 2,
                                [fixture_replicate("p", 60.0, False), fixture_replicate("d", 80.0, True)])
        raise AssertionError("a cell must refuse to pool a deviating replicate with protocol ones")
    except SystemExit as e:
        assert "would be pooled" in str(e), str(e)
    try:
        rt.sr.require_one_protocol([protocol, deviating], "fixture table")
        raise AssertionError("a table must refuse to hold a deviating row beside protocol rows")
    except SystemExit as e:
        assert "fx-local-judge-arm" in str(e), str(e)

    cells = [protocol, deviating, floor]
    rt.attach_floors(cells)
    assert protocol["floor"] == "not recorded", "a floor judged off the pin never stands beside a protocol arm"
    assert deviating["floor"].startswith("31.00 (`benchmark-results/fx-floor-local"), deviating["floor"]

    saved = (rt.manifest_cells, rt.unmanifested_result_cells, rt.README_ROWS, rt.index_route_status,
             rt.manifest_result_files)
    try:
        fresh = [cell(protocol["source"], "fx-protocol-arm", False, 60.0),
                 cell(deviating["source"], "fx-local-judge-arm", True, 80.0)]
        rt.manifest_cells = lambda: [dict(c) for c in fresh]
        rt.unmanifested_result_cells = lambda: []
        page = rt.evidence_page()
        replicate_section = page.split("## Replicate arms", 1)[1].split("## ", 1)[0]
        assert "fx-protocol-arm" in replicate_section and "fx-local-judge-arm" not in replicate_section, \
            "the deviating row must not render in the protocol table"
        assert rt.DEVIATION_HEADING in page, "the deviation table is labelled"
        deviation_section = page.split(rt.DEVIATION_HEADING, 1)[1].split("\n## ", 1)[0]
        assert "fx-local-judge-arm" in deviation_section and "local:qwen3-1.7b" in deviation_section
        assert "fx-protocol-arm" not in deviation_section

        rt.README_ROWS = [(protocol["source"], "FX protocol"), (deviating["source"], "FX local judge")]
        rt.index_route_status = lambda c, files: ""
        rt.manifest_result_files = lambda source: []
        block = rt.readme_block()
        main_table, _, rest = block.partition("Protocol deviations:")
        assert "FX protocol" in main_table and "FX local judge" not in main_table, block
        assert "FX local judge" in rest and "protocol deviation: judged by `local:qwen3-1.7b`" in rest, block
        rt.README_ROWS = [(protocol["source"], "FX protocol")]
        assert "Protocol deviations" not in rt.readme_block(), "no deviation table without a deviating row"
    finally:
        (rt.manifest_cells, rt.unmanifested_result_cells, rt.README_ROWS, rt.index_route_status,
         rt.manifest_result_files) = saved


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
    check_protocol_deviations(rt)
    print("check_evidence_page: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
