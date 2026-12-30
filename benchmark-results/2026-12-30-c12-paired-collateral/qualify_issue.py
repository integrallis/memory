#!/usr/bin/env python3
"""Report #278's existing December 5 rule separately from this record's stricter FAIL."""
import json
from pathlib import Path
from summarize import ARMS, DATASETS, evaluate, require, sha

HERE = Path(__file__).resolve().parent
RULE_FILE = HERE.parent / "2026-12-04-c12-session-facts" / "README.md"
RULE_SHA = "b3dce35d1c7f25d2905daae0c61c54a9f6b03049e8023a34f24b99e55eb9bb27"


def excluded_losses(cell):
    excluded = []
    for loss in cell["evidenceCollateralLosses"]:
        require(bool(loss["gold"]), "loss has no gold breakdown")
        require(all(type(g["forgotten"]) is bool and type(g["statesAnswer"]) is bool
                    for g in loss["gold"]), "invalid gold classification")
        live = [gold for gold in loss["gold"] if not gold["forgotten"]]
        require(bool(live), "loss has no live gold and is not collateral")
        if not any(gold["statesAnswer"] for gold in live):
            excluded.append(loss["question"])
    require(len(set(excluded)) == len(excluded), "duplicate excluded loss")
    return excluded


def qualify(result):
    strict = evaluate(result)
    rows = []
    for dataset in DATASETS:
        for arm in ARMS:
            cell = result["datasets"][dataset]["cells"]["server"][arm]
            excluded = excluded_losses(cell)
            rows.append(dict(dataset=dataset, arm=arm, exclusiveLeaks=cell["leakAllExclusive"],
                             collateralPopulation=cell["evidenceCollateralPopulation"],
                             collateralPresentBefore=cell["evidenceCollateralPresentBefore"],
                             rawCollateralLoss=cell["evidenceCollateralLossAll"],
                             excludedByExistingRule=excluded,
                             approvedCollateralLoss=cell["evidenceCollateralLossAll"] - len(excluded)))
    verdict = "pass"
    if any(row["decision"] == "no verdict" for row in strict["datasets"].values()):
        verdict = "no verdict"
    elif any(row["exclusiveLeaks"] or row["approvedCollateralLoss"]
             for row in rows if row["arm"] == ARMS[1]):
        verdict = "fail"
    return dict(strictProtocolDecision=strict["decision"], approvedIssueRuleDecision=verdict,
                ruleDate="2026-12-05", ruleFile=str(RULE_FILE.relative_to(HERE.parent.parent)),
                ruleSha256=RULE_SHA, rows=rows,
                limitation="LongMemEval-S uses artificial paired full histories, not natural shared conversations; scripted extractor, no reader quality claim")


def main():
    require(sha(RULE_FILE) == RULE_SHA, "the previously approved rule changed")
    metadata = json.loads((HERE / "raw/metadata.json").read_text())
    require(metadata["status"] == "complete" and metadata["exitCode"] == 0, "incomplete run")
    require(sha(HERE / "raw/result.json") == metadata["resultSha256"], "result hash mismatch")
    report = qualify(json.loads((HERE / "raw/result.json").read_text()))
    (HERE / "issue-acceptance.json").write_text(json.dumps(report, indent=2, sort_keys=True) + "\n")
    lines = ["# Generated results", "",
             "Frozen strict protocol: **" + report["strictProtocolDecision"].upper() + "**.", "",
             "Existing owner-approved C12 rule (2026-12-05): **" + report["approvedIssueRuleDecision"].upper() + "**.", "",
             "| dataset | arm | exclusive leaks | collateral present / population | raw loss | excluded by existing rule | approved loss |",
             "|---|---|---:|---:|---:|---:|---:|"]
    for row in report["rows"]:
        lines.append(f'| {row["dataset"]} | {row["arm"]} | {row["exclusiveLeaks"]} | '
                     f'{row["collateralPresentBefore"]} / {row["collateralPopulation"]} | '
                     f'{row["rawCollateralLoss"]} | {len(row["excludedByExistingRule"])} | '
                     f'{row["approvedCollateralLoss"]} |')
    lines.extend(["", report["limitation"] + ".", ""])
    (HERE / "SUMMARY.md").write_text("\n".join(lines))
    print(json.dumps(report, indent=2, sort_keys=True))


if __name__ == "__main__":
    main()
