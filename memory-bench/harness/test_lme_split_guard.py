"""LongMemEval splits are never pooled in one table (#78).

The oracle split (`longmemeval_oracle.json`, evidence sessions only) is a control: a number on it says
how much retrieval difficulty was removed. It is never averaged with, ranked beside, or tabulated in
the same table as a LongMemEval-S result. These cases run the real table builders over the committed
result files and over result-shaped rows, and enumerate every table builder in the repository so a new
one cannot skip the guard.

`benchmark-results/EVIDENCE.md` names the split in every LongMemEval row written from #78 on; the
rows written before it are listed in check_evidence_splits.py and may only shrink.

    python -m pytest -v test_lme_split_guard.py
"""

import importlib.util
import re
import sys
from pathlib import Path

import pytest

HERE = Path(__file__).resolve().parent
REPO = HERE.parent.parent
sys.path.insert(0, str(REPO / "memory-bench" / "vps"))
sys.path.insert(0, str(HERE))

import summarize_replicates as sr  # noqa: E402


def load_regenerate_table():
    path = REPO / "benchmark-results" / "2026-09-sota-campaign" / "regenerate_table.py"
    spec = importlib.util.spec_from_file_location("regenerate_table_split_guard", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def row(label, split, score=60.0):
    return {"label": label, "status": "ok", "split": split, "score": score, "secondary": score,
            "secondary_metric": "task-avg", "metric": "judged acc", "per_sample": {}, "questions": 500}


# --- the guard --------------------------------------------------------------------------------------

def test_one_table_refuses_an_oracle_row_beside_an_s_row():
    with pytest.raises(SystemExit) as refused:
        sr.require_one_split([row("s-arm", "s"), row("oracle-arm", "oracle")], "fixture table")
    assert "oracle" in str(refused.value) and "#78" in str(refused.value)


def test_rows_of_one_split_pass_and_a_row_without_a_split_label_is_not_a_second_split():
    rows = [row("s-1", "s"), row("s-2", "s"), row("pre-78", None)]
    assert sr.require_one_split(rows, "fixture table") == rows
    oracle = [row("o-1", "oracle")]
    assert sr.require_one_split(oracle, "fixture table") == oracle


def test_the_protocol_guard_every_table_builder_calls_also_refuses_mixed_splits():
    # require_one_protocol is what every table builder already calls (#318); one protocol includes
    # one split, so no caller can pool the splits by calling only that.
    with pytest.raises(SystemExit):
        sr.require_one_protocol([row("s-arm", "s"), row("oracle-arm", "oracle")], "fixture table")


def test_aggregate_refuses_to_average_the_splits():
    with pytest.raises(SystemExit):
        sr.aggregate([row("s-arm", "s", 68.0), row("oracle-arm", "oracle", 90.0)], 2)


# --- the committed evidence page ---------------------------------------------------------------------

def tables(page):
    """Each markdown table on the page with the heading it sits under."""
    found, heading, current = [], None, None
    for line in page.splitlines():
        if line.startswith("#"):
            heading = line
        if line.startswith("|"):
            if current is None:
                current = (heading, [])
                found.append(current)
            current[1].append(line)
        else:
            current = None
    return found


def test_the_evidence_page_puts_the_oracle_control_in_no_table_that_holds_an_s_row():
    page = load_regenerate_table().evidence_page()
    oracle_tables = [(h, t) for h, t in tables(page) if any("oracle split" in r for r in t[2:])]
    assert oracle_tables, "the committed oracle control (G12) is expected on the evidence page"
    for heading, table in oracle_tables:
        body = table[2:]
        s_rows = [r for r in body if "LongMemEval-S" in r]
        assert not s_rows, f"{heading}: the oracle control is tabulated beside S rows: {s_rows}"
        assert all("oracle split" in r for r in body), f"{heading}: a non-oracle row shares the control's table"


def test_the_oracle_control_is_not_labelled_longmemeval_s():
    page = load_regenerate_table().evidence_page()
    assert "LongMemEval-S (oracle split)" not in page


# --- every table builder goes through the guard -------------------------------------------------------

# A table builder reads replicate rows: it calls one of these. Each must reach the split guard,
# directly or through require_one_protocol / aggregate (which call it).
BUILDER_CALLS = re.compile(r"\b(summarise_replicate|cell_from_replicates|manifest_cells)\s*\(")
GUARDED = re.compile(r"\b(require_one_split|require_one_protocol|aggregate)\s*\(")


def builder_files():
    roots = [REPO / "benchmark-results", REPO / "memory-bench" / "vps", REPO / "memory-bench" / "harness"]
    for root in roots:
        for path in sorted(root.rglob("*.py")):
            if path.name.startswith("test_") or path.name.startswith("check_") or "results" in path.parts:
                continue
            text = path.read_text(encoding="utf-8")
            if BUILDER_CALLS.search(text):
                yield path, text


def test_every_table_builder_reaches_the_split_guard():
    files = list(builder_files())
    names = {p.name for p, _ in files}
    assert {"summarize_replicates.py", "regenerate_table.py"} <= names, names
    for path, text in files:
        assert GUARDED.search(text), f"{path.relative_to(REPO)} builds a table without the split guard"


def test_aggregate_and_the_protocol_guard_call_the_split_guard():
    import inspect
    assert "require_one_split(" in inspect.getsource(sr.require_one_protocol)
    assert "require_one_protocol(" in inspect.getsource(sr.aggregate)


# --- the EVIDENCE.md split rule ----------------------------------------------------------------------

def test_evidence_header_states_the_split_rule():
    head = (REPO / "benchmark-results" / "EVIDENCE.md").read_text(encoding="utf-8").split("## Established")[0]
    assert "split" in head.lower() and "oracle" in head.lower(), "EVIDENCE.md header carries no split rule (#78)"


def test_every_new_longmemeval_row_names_its_split():
    import check_evidence_splits as ces
    assert ces.violations(ces.EVIDENCE.read_text(encoding="utf-8")) == []


def test_a_new_row_without_its_split_is_caught_and_a_named_split_passes():
    import check_evidence_splits as ces
    text = ("| E9001 | A finding on LongMemEval at k=10. | measured |\n"
            "| E9002 | A finding on LongMemEval-S at k=10. | measured |\n"
            "| E9003 | The oracle split control on LongMemEval. | measured |\n")
    assert ces.violations(text) == ["E9001"]


def test_the_grandfathered_list_only_shrinks():
    import check_evidence_splits as ces
    text = ces.EVIDENCE.read_text(encoding="utf-8")
    assert ces.stale_grandfathered(text) == []
    # a grandfathered row rewritten to name its split must leave the list
    assert "E2" in ces.stale_grandfathered("| E2 | k=1 on LongMemEval-S. | x |\n")


# --- review 2026-12-06: an unlabelled LongMemEval-S cell is an S row -----------------------------------

def cell(label, competency, split=None):
    r = row(label, split)
    r["competency"] = competency
    return r


def test_an_unlabelled_longmemeval_s_cell_is_refused_beside_an_oracle_cell():
    # Every LongMemEval-S cell on the evidence page predates the split label; reading "no label" as
    # "no split" let the guard accept them beside the oracle control.
    with pytest.raises(SystemExit):
        sr.require_one_split([cell("s-arm", "LongMemEval-S"), cell("oracle", "LongMemEval", "oracle")],
                             "fixture table")


def test_unlabelled_rows_of_other_benchmarks_are_not_a_split():
    rows = [cell("locomo", "LoCoMo-10"), cell("cr", "Conflict_Resolution"), cell("s", "LongMemEval-S")]
    assert sr.require_one_split(rows, "fixture table") == rows


def test_with_the_routing_disabled_the_evidence_page_refuses_to_build(monkeypatch):
    # The guard, not the routing, is what keeps the oracle control out of the S table: route every cell
    # to the headline table and the page must refuse.
    module = load_regenerate_table()
    monkeypatch.setattr(module, "split_controls", lambda cells: (list(cells), []))
    with pytest.raises(SystemExit) as refused:
        module.evidence_page()
    assert "oracle" in str(refused.value)
