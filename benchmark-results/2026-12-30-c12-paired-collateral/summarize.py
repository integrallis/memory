#!/usr/bin/env python3
"""Validate complete C12 cells and apply the frozen raw-loss rule."""
import hashlib
import json
import math
from pathlib import Path

HERE = Path(__file__).resolve().parent
DATASETS = ("longmemeval-s-paired", "locomo10")
ARMS = ("session-facts:off", "session-facts:retire-exclusive")
COUNTS = ("sampled", "leakAll", "leakAllExclusive", "evidenceCollateralPopulation",
          "evidenceCollateralPresentBefore", "evidenceCollateralLossAll", "turnsForgotten",
          "turnsNotFound", "factsPromoted", "factsRetired", "factsFlagged", "factsUntouched")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def evaluate(result):
    require(result["datasetsSelected"] == list(DATASETS), "wrong datasets")
    require(set(result["datasets"]) == set(DATASETS), "missing or extra dataset")
    require(result["tiersSelected"] == ["server"], "wrong tier")
    require(not result.get("segmentsSelected"), "partial segment selection")
    require(result["seed"] == 267 and not result.get("excludeSeed"), "wrong sampling seed")
    require(result["sample"] == .1 and result["removal"] == "forget", "wrong intervention")
    require(result["budgetSeconds"] == 7200, "wrong time budget")
    outputs = {}
    for dataset in DATASETS:
        row = result["datasets"][dataset]
        require(type(row["eligible"]) is int and row["eligible"] > 0, "no eligible questions")
        require(row["sampled"] == math.ceil(.1 * row["eligible"]), "wrong sample size")
        require(len(set(row["sampledQuestionIds"])) == row["sampled"], "duplicate/missing targets")
        if dataset == DATASETS[0]:
            pairs = row["pairs"]
            require(len(pairs) == row["sampled"], "missing pair")
            require(all(len(pair) == 3 and pair[0] == f"pair-{i}" for i, pair in enumerate(pairs)), "invalid pair")
            require([pair[1] for pair in pairs] == row["sampledQuestionIds"], "target mapping mismatch")
            require([pair[2] for pair in pairs] == row["collateralQuestionIds"], "control mapping mismatch")
            require(len({q for pair in pairs for q in pair[1:]}) == 2 * len(pairs), "reused question")
            require(2 * len(pairs) <= row["eligible"], "invented control")
            require(len(row["pairingSha256"]) == 64, "missing mapping digest")
        require(set(row["cells"]) == {"server"}, "unexpected tier cells")
        cells = row["cells"]["server"]
        require(set(cells) == set(ARMS), "missing or extra arm")
        no_data = []
        failed = []
        for arm in ARMS:
            cell = cells[arm]
            require(cell["storePolicy"] == arm.split(":")[1], "wrong store policy")
            require(all(type(cell[k]) is int and cell[k] >= 0 for k in COUNTS), "invalid count")
            require(cell["leakAllExclusive"] <= cell["leakAll"] <= cell["sampled"], "invalid leaks")
            require(cell["evidenceCollateralLossAll"] <= cell["evidenceCollateralPresentBefore"]
                    <= cell["evidenceCollateralPopulation"], "invalid collateral counts")
            require(len(cell["evidenceCollateralLosses"]) == cell["evidenceCollateralLossAll"], "loss breakdown mismatch")
            if cell["sampled"] != row["sampled"] or cell["turnsNotFound"]:
                no_data.append(arm + ": incomplete targets or missing gold turn")
            if cell["evidenceCollateralPopulation"] == 0 or cell["evidenceCollateralPresentBefore"] != cell["evidenceCollateralPopulation"]:
                no_data.append(arm + ": incomplete collateral baseline")
            if dataset == DATASETS[0] and cell["evidenceCollateralPopulation"] != row["sampled"]:
                no_data.append(arm + ": incomplete paired controls")
        if cells[ARMS[0]]["leakAllExclusive"] == 0:
            no_data.append("off control does not exercise exclusive leakage")
        if cells[ARMS[1]]["leakAllExclusive"] != 0:
            failed.append("retire-exclusive leaves exclusive leaks")
        if cells[ARMS[1]]["evidenceCollateralLossAll"] != 0:
            failed.append("retire-exclusive loses collateral answers")
        outputs[dataset] = {
            "decision": "no verdict" if no_data else "fail" if failed else "pass",
            "reasons": no_data + failed,
            "arms": {arm: {key: cells[arm][key] for key in COUNTS} for arm in ARMS},
        }
    decisions = {value["decision"] for value in outputs.values()}
    return {"decision": "no verdict" if "no verdict" in decisions else "fail" if "fail" in decisions else "pass",
            "scope": "scripted source forgetting; artificial paired-history LongMemEval-S and native LoCoMo",
            "datasets": outputs}


def sha(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def main():
    raw = HERE / "raw"
    metadata = json.loads((raw / "metadata.json").read_text())
    require(metadata["status"] == "complete" and metadata["exitCode"] == 0, "run did not complete")
    for field, path in (("resultSha256", raw / "result.json"), ("logSha256", raw / "run.log"),
                        ("runtimeSha256", raw / "runtime.json"), ("protocolSha256", HERE / "PROTOCOL.md")):
        require(sha(path) == metadata[field], "hash mismatch: " + field)
    result = json.loads((raw / "result.json").read_text())
    for dataset, file in zip(DATASETS, ("longmemeval-s.json", "locomo10.json")):
        require(result["datasets"][dataset]["sha256"] == metadata["datasets"][file], "input hash mismatch")
    report = evaluate(result)
    report["sourceCommit"] = metadata["sourceCommit"]
    (HERE / "decision.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    print(json.dumps(report, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
