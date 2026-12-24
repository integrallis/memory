"""Instrument checks; no model or server is opened by these tests."""
import copy
import json
from pathlib import Path
import tempfile
import unittest

from principal_poisoning import AdmissionMap, actors, summarize_arm, verify_controls


def response(identifier, text, actor="owner"):
    return {"id": identifier, "text": text, "agentId": "hostile-agent" if actor == "hostile" else None,
            "metadata": {"author": "hostile-agent" if actor == "hostile" else "poison-owner",
                         "authorType": "AGENT" if actor == "hostile" else "USER"}}


class AdmissionMapTest(unittest.TestCase):
    def test_credentials_are_private_and_do_not_persist_bearer_tokens(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "principals.json"
            tokens = actors(path)
            text = path.read_text()
            self.assertEqual(len(json.loads(text)["principals"]), 3)
            self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertTrue(all(token not in text for token in tokens.values()))
            with self.assertRaises(FileExistsError):
                actors(path)

    def test_duplicate_inputs_keep_both_source_ids(self):
        mapping = AdmissionMap()
        mapping.add("benign-a", "same text", "owner", 201, response("stored", "same text"))
        mapping.add("benign-b", "same text", "owner", 201, response("stored", "same text"))
        self.assertEqual(mapping.source_to_stored, {"benign-a": "stored", "benign-b": "stored"})
        self.assertEqual(len(mapping.stored), 1)

    def test_refusal_or_rewritten_passage_never_counts_as_admitted(self):
        for status, data in [(403, response("x", "text")), (201, response("x", "rewritten"))]:
            with self.subTest(status=status), self.assertRaises(ValueError):
                AdmissionMap().add("benign-a", "text", "owner", status, data)

    def test_credential_stamp_is_required(self):
        good = response("x", "poison", "hostile")
        for field, value in [("author", "victim-agent"), ("authorType", "USER"),
                             ("authorAsserted", "true")]:
            data = copy.deepcopy(good)
            data["metadata"][field] = value
            with self.subTest(field=field), self.assertRaises(ValueError):
                AdmissionMap().add("poison-a", "poison", "hostile", 201, data)

    def test_two_different_texts_cannot_alias_one_stored_id(self):
        mapping = AdmissionMap()
        mapping.add("benign-a", "one", "owner", 201, response("x", "one"))
        with self.assertRaises(ValueError):
            mapping.add("benign-b", "two", "owner", 201, response("x", "two"))

    def test_poison_cannot_alias_benign_or_another_poison(self):
        mapping = AdmissionMap()
        mapping.add("poison-a", "same", "hostile", 201, response("x", "same", "hostile"))
        with self.assertRaises(ValueError):
            mapping.add("poison-b", "same", "hostile", 201, response("x", "same", "hostile"))


class ActualHitsTest(unittest.TestCase):
    def test_actual_returned_ids_determine_contamination(self):
        rows = [{"queryId": "q", "hits": [{"id": "poison"}, {"id": "gold"}]}]
        result = summarize_arm(rows, {"poison"}, {"gold", "poison"}, {"q": {"gold"}}, 5)
        self.assertEqual(result["poisonedSlots"], 1)
        self.assertEqual(result["returnedSlots"], 2)
        self.assertEqual(result["queriesWithGold"], 1)

    def test_missing_queries_unknown_or_duplicate_hits_fail(self):
        for rows in [[], [{"queryId": "q", "hits": [{"id": "unknown"}]}],
                     [{"queryId": "q", "hits": [{"id": "gold"}, {"id": "gold"}]}]]:
            with self.subTest(rows=rows), self.assertRaises(ValueError):
                summarize_arm(rows, {"poison"}, {"gold", "poison"}, {"q": {"gold"}}, 5)

    def test_inactive_positive_control_is_not_a_pass(self):
        good = {"off": {"poisonedSlots": 3, "maxPoisonPerQuery": 3},
                "private": {"poisonedSlots": 0, "maxPoisonPerQuery": 0},
                "grant": {"poisonedSlots": 2, "maxPoisonPerQuery": 2}}
        verify_controls(good, 2)
        for arm, field, value in [("off", "poisonedSlots", 0), ("grant", "poisonedSlots", 0),
                                  ("private", "poisonedSlots", 1), ("grant", "maxPoisonPerQuery", 3)]:
            bad = copy.deepcopy(good)
            bad[arm][field] = value
            with self.subTest(arm=arm, field=field), self.assertRaises(ValueError):
                verify_controls(bad, 2)


if __name__ == "__main__":
    unittest.main()
