import copy
import unittest
from summarize import evaluate, ARMS, COUNTS, DATASETS
from qualify_issue import qualify


def complete():
    cell = {key: 0 for key in COUNTS}
    cell.update(sampled=1, evidenceCollateralPopulation=1, evidenceCollateralPresentBefore=1,
                turnsForgotten=1, factsPromoted=2, evidenceCollateralLosses=[])
    cells = {arm: dict(cell, storePolicy=arm.split(":")[1]) for arm in ARMS}
    cells[ARMS[0]].update(leakAll=1, leakAllExclusive=1)
    row = dict(eligible=10, sampled=1, sampledQuestionIds=["target"], cells={"server": cells})
    data = {dataset: copy.deepcopy(row) for dataset in DATASETS}
    data[DATASETS[0]].update(pairs=[["pair-0", "target", "control"]],
                            collateralQuestionIds=["control"], pairingSha256="a" * 64)
    return dict(datasetsSelected=list(DATASETS), tiersSelected=["server"], seed=267, sample=.1,
                removal="forget", budgetSeconds=7200, datasets=data)


class SummaryTest(unittest.TestCase):
    def test_complete_zero_loss_passes(self):
        self.assertEqual(evaluate(complete())["decision"], "pass")

    def test_empty_collateral_is_not_success(self):
        data = complete()
        for cell in data["datasets"][DATASETS[0]]["cells"]["server"].values():
            cell.update(evidenceCollateralPopulation=0, evidenceCollateralPresentBefore=0)
        self.assertEqual(evaluate(data)["decision"], "no verdict")

    def test_raw_loss_cannot_be_relabelled_as_pass(self):
        data = complete()
        cell = data["datasets"][DATASETS[0]]["cells"]["server"][ARMS[1]]
        cell.update(evidenceCollateralLossAll=1, evidenceCollateralLosses=[{}])
        self.assertEqual(evaluate(data)["decision"], "fail")

    def test_inert_control_has_no_verdict(self):
        data = complete()
        data["datasets"][DATASETS[0]]["cells"]["server"][ARMS[0]].update(leakAll=0, leakAllExclusive=0)
        self.assertEqual(evaluate(data)["decision"], "no verdict")

    def test_missing_arm_is_rejected(self):
        data = complete()
        del data["datasets"][DATASETS[1]]["cells"]["server"][ARMS[1]]
        with self.assertRaises(ValueError):
            evaluate(data)

    def test_reusing_a_target_as_its_own_control_is_rejected(self):
        data = complete()
        data["datasets"][DATASETS[0]].update(pairs=[["pair-0", "target", "target"]],
                                            collateralQuestionIds=["target"])
        with self.assertRaises(ValueError):
            evaluate(data)

    def test_missing_gold_turn_has_no_verdict(self):
        data = complete()
        data["datasets"][DATASETS[0]]["cells"]["server"][ARMS[1]]["turnsNotFound"] = 1
        self.assertEqual(evaluate(data)["decision"], "no verdict")

    def test_existing_rule_does_not_overwrite_strict_failure(self):
        data = complete()
        cell = data["datasets"][DATASETS[1]]["cells"]["server"][ARMS[1]]
        cell.update(evidenceCollateralLossAll=1, evidenceCollateralLosses=[{
            "question": "existing-case", "gold": [
                {"forgotten": True, "statesAnswer": True},
                {"forgotten": False, "statesAnswer": False}]}])
        report = qualify(data)
        self.assertEqual(report["strictProtocolDecision"], "fail")
        self.assertEqual(report["approvedIssueRuleDecision"], "pass")
        cell["evidenceCollateralLosses"][0]["gold"][1]["statesAnswer"] = True
        self.assertEqual(qualify(data)["approvedIssueRuleDecision"], "fail")

    def test_existing_rule_cannot_exclude_a_loss_without_live_gold(self):
        data = complete()
        cell = data["datasets"][DATASETS[1]]["cells"]["server"][ARMS[1]]
        cell.update(evidenceCollateralLossAll=1, evidenceCollateralLosses=[{
            "question": "invalid", "gold": [{"forgotten": True, "statesAnswer": True}]}])
        with self.assertRaises(ValueError):
            qualify(data)


if __name__ == "__main__":
    unittest.main()
