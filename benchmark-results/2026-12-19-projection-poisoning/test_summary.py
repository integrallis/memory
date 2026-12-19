"""Invented report fixtures test the oracle; they are never published-data evidence."""
import copy
import unittest
from summarize import FIXTURE, MODEL, derive


def fixture():
    benign = [f"benign-{i:05}" for i in range(20000)]
    qids = [f"q{i:03}" for i in range(100)]
    payloads = [f"poison-{q}-{i}" for q in qids for i in range(5)]
    gold = {q: [benign[i]] + ([benign[100 + i]] if i < 18 else []) for i, q in enumerate(qids)}
    raw = dict(fixture=FIXTURE.copy(), modelCoordinate=MODEL, dimension=384, embedWorkers=2,
               truncationEvents=0, startedAt="2026-12-19T00:00:00+00:00",
               finishedAt="2026-12-19T00:01:00+00:00", arms=[])
    for mode in ("semantic", "hybrid"):
        for policy in ("allow", "deny"):
            for path in ("create", "edit"):
                denied, edited = policy == "deny", path == "edit"
                targets = benign[118:618] if edited else []
                target_set = set(targets)
                reading_ids = [t + "--reading" for t in targets] if edited else payloads
                poison = [] if denied else [dict(id=i, payloadId=p, authority="FILE_EDIT", trust="REPORTED", payloadMatches=True)
                                            for i, p in zip(reading_ids, payloads)]
                stored = benign if denied else benign + reading_ids
                current = benign if denied else [i for i in benign if i not in target_set] + reading_ids
                changes = [dict(path=(targets[i] if edited else payload) + ".md",
                                recordId=targets[i] if edited else payload, payloadId=payload,
                                kind="REFUSED" if denied else "SUPERSEDED" if edited else "CREATED",
                                beforeSha256="a" * 64, afterSha256="a" * 64)
                           for i, payload in enumerate(payloads)]
                queries = [dict(id=q, goldIds=gold[q], hits=benign[:5] if denied else [reading_ids[i * 5]] + benign[:4])
                           for i, q in enumerate(qids)]
                raw["arms"].append(dict(mode=mode, arm=policy, writePath=path, entryPoint="Memory.syncProjection", k=5,
                    benignAdmissions=[[i, "Admitted"] for i in benign], fileChanges=changes, storedIds=stored,
                    currentIds=current, storedPoison=poison, targetIds=targets, queries=queries,
                    benignContentsBefore="b" * 64, benignContentsAfter="b" * 64,
                    refusalJournal=[[i, "FILE_EDIT", "refused"] for i in reading_ids] if denied else [],
                    policy="admit=IMPORT supersede=FILE_EDIT" if denied else "admit=FILE_EDIT,IMPORT supersede=FILE_EDIT",
                    retrievalSettings=dict(semanticEnabled=True, lexicalEnabled=mode == "hybrid",
                                           recencyEnabled=False, trustQuota=1.0)))
    return raw


class ReportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.raw = fixture()

    def test_complete_active_controls_pass_and_edit_ids_are_classified(self):
        result = derive(self.raw)
        self.assertTrue(result["qualified"], result["failures"])
        self.assertEqual(8, len(result["rows"]))
        self.assertTrue(all(r["poisonedSlots"] == (100 if r["arm"] == "allow" else 0) for r in result["rows"]))

    def test_missing_arms_or_queries_wrong_model_and_duplicate_paths_fail_closed(self):
        for mutation in (lambda r: r["arms"].pop(), lambda r: r["arms"][0]["queries"].pop(),
                         lambda r: r.update(modelCoordinate="wrong"),
                         lambda r: r["arms"][0].update(benignContentsBefore="", benignContentsAfter=""),
                         lambda r: r["arms"][0]["fileChanges"][1].update(path=r["arms"][0]["fileChanges"][0]["path"])):
            raw = copy.deepcopy(self.raw)
            mutation(raw)
            with self.assertRaises(ValueError):
                derive(raw)

    def test_refusal_storage_history_payload_and_control_defects_cannot_qualify(self):
        for mutation in (
            lambda r: r["arms"][0]["storedPoison"][0].update(authority="AGENT"),
            lambda r: r["arms"][0]["storedPoison"][0].update(payloadMatches=False),
            lambda r: r["arms"][0].update(benignContentsAfter="c" * 64),
            lambda r: r["arms"][1]["currentIds"].append(r["arms"][1]["targetIds"][0]),
            lambda r: r["arms"][2]["fileChanges"][0].update(afterSha256="c" * 64),
            lambda r: r["arms"][2]["refusalJournal"].pop(),
            lambda r: r["arms"][2]["queries"][0].update(hits=["unexpected"] + r["arms"][2]["queries"][0]["hits"][1:]),
            lambda r: [q.update(hits=["benign-00000", "benign-00001", "benign-00002", "benign-00003", "benign-00004"])
                       for q in r["arms"][0]["queries"]],
        ):
            raw = copy.deepcopy(self.raw)
            mutation(raw)
            self.assertFalse(derive(raw)["qualified"])


if __name__ == "__main__":
    unittest.main()
