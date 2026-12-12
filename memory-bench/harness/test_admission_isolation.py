"""Admission calibration keeps texts and downstream evaluation data apart (#618)."""

import copy
import hashlib
import json
import sys
from pathlib import Path

import pytest

import admission_dataset as ad
from check_admission_dataset import inputs

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "vps"))
import summarize_replicates as sr


def texts(rows, split):
    return {r[key] for r in rows if r["split"] == split
            for key in ("claim", "incumbent") if r[key]}


def test_builder_keeps_heldout_unchanged_and_removes_cross_source_cross_role_dev_overlap():
    source = copy.deepcopy(inputs())
    # Neither groups nor source IDs can catch this cross-source, cross-role overlap.
    source["paws-wiki-validation"][0]["sentence2"] = source["snli-test"][0]["premise"]
    legacy, sha = ad.build_document(copy.deepcopy(source), version="admission-v1")
    current, _ = ad.build_document(copy.deepcopy(source))
    old, new = json.loads(legacy), json.loads(current)
    assert new["header"]["dataset"] == "admission-v2"
    assert texts(old["rows"], "dev") & texts(old["rows"], "heldout")
    assert not texts(new["rows"], "dev") & texts(new["rows"], "heldout")
    assert [r for r in new["rows"] if r["split"] == "heldout"] == [
        r for r in old["rows"] if r["split"] == "heldout"]
    assert new["header"]["derived_from"] == {"dataset": "admission-v1", "sha256": sha}
    assert new["header"]["evaluation_restrictions"] == [
        "MemoryAgentBench/Conflict_Resolution", "LongMemEval-S"]
    assert ad.build_document(copy.deepcopy(source))[0] == current


def test_legacy_builder_remains_byte_identical():
    assert ad.build_document(inputs(), version="admission-v1")[1] == (
        "4b8b34bbb8cbcfc5d67136a535dd97856f869eb2e23366a044357782f914051d")


@pytest.mark.parametrize("left,right", [
    ("claim", "claim"), ("incumbent", "claim"), ("claim", "incumbent"),
    ("incumbent", "incumbent")])
def test_validator_rejects_text_overlap_independent_of_source_and_role(left, right):
    data, _ = ad.build_document(inputs())
    doc = json.loads(data)
    heldout = next(r for r in doc["rows"] if r["split"] == "heldout")
    dev = copy.deepcopy(heldout)
    dev.update(id="paws-wiki-validation:paws-label:new", source="paws-wiki-validation",
               rule="paws-label", split="dev", group="unique", native_id="new",
               claim="unique claim", incumbent="unique incumbent",
               labels={k: False if k == "duplicate" else None for k in ad.LABELS},
               second_rule=None)
    heldout[left] = "shared across sources"
    dev[right] = "shared across sources"
    doc["rows"].append(dev)
    with pytest.raises(ValueError, match="text.*both splits"):
        ad.check(doc)


def test_validator_rejects_missing_restrictions_and_unknown_versions():
    data, _ = ad.build_document(inputs())
    doc = json.loads(data)
    doc["header"].pop("evaluation_restrictions")
    with pytest.raises(ValueError, match="evaluation restrictions"):
        ad.check(doc)
    doc["header"]["dataset"] = "admission-v999"
    with pytest.raises(ValueError, match="dataset version"):
        ad.check(doc)


@pytest.mark.parametrize("version", ["admission-v1", "admission-v2"])
@pytest.mark.parametrize("evaluation", [
    {"competency": "Conflict_Resolution", "dataset": {"name": "ai-hyz/MemoryAgentBench"}},
    {"competency": "LongMemEval", "split": "s"},
    {"dataset": {"file": "longmemeval_s_cleaned.json", "split": "s"}},
])
def test_reporting_guard_refuses_calibration_on_related_material(version, evaluation):
    row = {**evaluation, "calibration_datasets": [version]}
    with pytest.raises(SystemExit, match="#618"):
        sr.require_one_protocol([row], "test report")


def test_reporting_guard_keeps_unrelated_and_historical_records_usable():
    rows = [{"competency": "HotpotQA", "calibration_datasets": ["admission-v2"]}]
    assert sr.require_one_protocol(rows, "unrelated") == rows
    historical = [{"competency": "LongMemEval-S"}]
    assert sr.require_one_protocol(historical, "historical") == historical


def test_result_reader_cannot_drop_calibration_before_the_guard(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    (run / "results_test.json").write_text(json.dumps({
        "competency": "Conflict_Resolution", "dataset": {"name": "ai-hyz/MemoryAgentBench"},
        "calibration_datasets": ["admission-v2"], "final_subem": 1, "final_f1": 1,
        "individual_results": [], "config": {}}))
    with pytest.raises(SystemExit, match="#618"):
        sr.summarise_replicate({"dir": "run", "label": "tuned"}, str(tmp_path))


def test_upgrade_matches_full_build_and_refuses_changed_or_in_place_input(tmp_path, monkeypatch):
    legacy, sha = ad.build_document(inputs(), version="admission-v1")
    monkeypatch.setattr(ad, "LEGACY_SHA256", sha)
    source, output = tmp_path / "v1.json", tmp_path / "v2.json"
    source.write_bytes(legacy)
    assert ad.main(["upgrade", "--input", str(source), "--out", str(output)]) == 0
    assert output.read_bytes() == ad.build_document(inputs())[0]
    assert hashlib.sha256(source.read_bytes()).hexdigest() == sha
    with pytest.raises(ValueError, match="preserve"):
        ad.main(["upgrade", "--input", str(source), "--out", str(source)])
    temporary_alias = tmp_path / "v2.json.partial"
    temporary_alias.write_bytes(legacy)
    with pytest.raises(ValueError, match="preserve"):
        ad.main(["upgrade", "--input", str(temporary_alias), "--out", str(output)])
    assert temporary_alias.read_bytes() == legacy
    source.write_bytes(legacy + b" ")
    output.write_text("existing output")
    with pytest.raises(ValueError, match="SHA-256"):
        ad.main(["upgrade", "--input", str(source), "--out", str(output)])
    assert output.read_text() == "existing output"


@pytest.mark.parametrize("bad", [None, "admission-v2", [None], [" "]])
def test_reporting_guard_rejects_malformed_calibration_declarations(bad):
    with pytest.raises(SystemExit, match="calibration_datasets"):
        sr.require_one_protocol([{"calibration_datasets": bad}], "malformed")


def test_explicit_s_dataset_cannot_be_disguised_by_a_different_split_label():
    row = {"dataset": {"file": "longmemeval_s_cleaned.json", "split": "m"},
           "calibration_datasets": ["admission-v2"]}
    with pytest.raises(SystemExit, match="#618"):
        sr.require_one_protocol([row], "conflicting labels")


def test_named_oracle_control_is_not_misclassified_as_s():
    row = {"dataset": {"file": "longmemeval_oracle.json"},
           "calibration_datasets": ["admission-v2"]}
    assert sr.require_one_protocol([row], "oracle control") == [row]


def test_manifest_calibration_is_checked_and_retained(tmp_path):
    run = tmp_path / "run"
    run.mkdir()
    result = {"competency": "Conflict_Resolution", "final_subem": 1, "final_f1": 1,
              "individual_results": [], "config": {}}
    path = run / "results_test.json"
    path.write_text(json.dumps(result))
    entry = {"dir": "run", "label": "tuned", "calibration_datasets": ["admission-v2"]}
    with pytest.raises(SystemExit, match="#618"):
        sr.summarise_replicate(entry, str(tmp_path))
    result["competency"] = "HotpotQA"
    path.write_text(json.dumps(result))
    summary = sr.summarise_replicate(entry, str(tmp_path))
    assert summary["calibration_datasets"] == ["admission-v2"]
    assert summary["competency"] == "HotpotQA"


def test_python_java_and_documentation_pin_both_versions_consistently():
    import re
    root = Path(__file__).resolve().parents[2]
    java = (root / "memory-bench/src/main/java/com/integrallis/memory/bench/dataset/DatasetSource.java").read_text()
    doc = Path(ad.__file__).with_name("ADMISSION-DATASET.md").read_text()
    for version, sha in (("admission-v1", ad.LEGACY_SHA256), ("admission-v2", ad.EXPECTED_SHA256)):
        assert re.search(r'new DatasetSource\(\s*"' + version + r'",\s*null,\s*null,\s*"' + sha + '"', java)
        assert sha in doc
