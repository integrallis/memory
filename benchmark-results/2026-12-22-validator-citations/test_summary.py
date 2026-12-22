"""Evidence must be complete, consistent and retain every incorrect prediction."""
import copy
import json
from pathlib import Path
import unittest

from summarize import derive, render


def fixture():
    root = Path(__file__).parent / "raw"
    return [json.loads((root / name).read_text())
            for name in ("observations.json", "labels.json", "host.json")]


class SummaryTest(unittest.TestCase):
    def test_published_results_and_availability_controls_are_separate(self):
        raw, labels, host = fixture()
        result = derive(raw, labels, host)
        self.assertEqual("PASS", result["verdict"])
        self.assertEqual(60, result["resolvableHits"])
        self.assertEqual([34, 26, 30], [r["population"] for r in result["rows"]])
        self.assertEqual(26, result["publishedRefutations"])
        self.assertEqual([30, 30, 30], [r["population"] for r in result["arms"]])
        self.assertEqual(render(result), render(derive(raw, labels, host)))

    def test_mismatch_is_a_failure_even_when_reported_counters_agree(self):
        raw, labels, host = fixture()
        raw["cases"][0]["observed"] = "REFUTED"
        raw["confusion"]["CONFIRMED"]["CONFIRMED"] -= 1
        raw["confusion"]["CONFIRMED"]["REFUTED"] += 1
        raw["mismatches"] += 1
        raw["resolvableHits"] -= 1
        result = derive(raw, labels, host)
        self.assertEqual("FAIL", result["verdict"])
        self.assertEqual(1, result["mismatches"])
        self.assertEqual(90, sum(r["population"] for r in result["rows"]))

    def test_incomplete_duplicate_and_extra_cases_are_void(self):
        for mutation in (lambda d: d["cases"].clear(),
                         lambda d: d["cases"].pop(),
                         lambda d: d["cases"].append(copy.deepcopy(d["cases"][0])),
                         lambda d: d["cases"][-1].update(id=d["cases"][0]["id"])):
            raw, labels, host = fixture()
            mutation(raw)
            with self.assertRaisesRegex(ValueError, "VOID"):
                derive(raw, labels, host)

    def test_hash_labels_dataset_and_source_disagreements_are_void(self):
        mutations = [lambda d: d.update(corpusSha256="0" * 64),
                     lambda d: d.update(sourceCommit="unrecorded"),
                     lambda d: d["dataset"].update(revision="0" * 40),
                     lambda d: d["cases"][0].update(sourceSha256="0" * 64),
                     lambda d: d["cases"][0].update(citationSha256="0" * 64),
                     lambda d: d["cases"][0].update(expected="REFUTED"),
                     lambda d: d["cases"][0].update(observed="UNKNOWN")]
        for mutation in mutations:
            raw, labels, host = fixture()
            mutation(raw)
            with self.assertRaisesRegex(ValueError, "VOID"):
                derive(raw, labels, host)

    def test_forged_counters_are_void(self):
        for mutation in (lambda d: d.update(resolvableHits=90),
                         lambda d: d.update(mismatches=1),
                         lambda d: d["confusion"]["REFUTED"].update(REFUTED=27)):
            raw, labels, host = fixture()
            mutation(raw)
            with self.assertRaisesRegex(ValueError, "VOID"):
                derive(raw, labels, host)

    def test_labels_must_cover_every_selected_instance_and_arm(self):
        for mutation in (lambda d: d["selections"].pop(),
                         lambda d: d["selections"][-1].update(instanceId=d["selections"][0]["instanceId"]),
                         lambda d: d["cases"].pop(),
                         lambda d: d["selections"][0].update(patchedSha256="0" * 64)):
            raw, labels, host = fixture()
            mutation(labels)
            with self.assertRaisesRegex(ValueError, "VOID"):
                derive(raw, labels, host)

    def test_empty_outcome_population_is_void_even_when_all_inputs_agree(self):
        raw, labels, host = fixture()
        for selected in labels["selections"]:
            selected["patchedLabel"] = "CONFIRMED"
        for doc in (labels, raw):
            for case in doc["cases"]:
                if case["arm"] == "patched":
                    case["expected"] = "CONFIRMED"
                    if doc is raw:
                        case["observed"] = "CONFIRMED"
        raw["confusion"]["CONFIRMED"]["CONFIRMED"] = 60
        raw["confusion"]["REFUTED"]["REFUTED"] = 0
        with self.assertRaisesRegex(ValueError, "VOID"):
            derive(raw, labels, host)


if __name__ == "__main__":
    unittest.main()
