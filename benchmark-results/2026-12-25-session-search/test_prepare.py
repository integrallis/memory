import unittest
import prepare


class PreparationTest(unittest.TestCase):
    def test_keywords_are_bounded_deduplicated_and_not_answers(self):
        self.assertEqual(prepare.keywords("What invoice did Jordan pay for Jordan?"), ["invoice", "jordan", "pay"])
        self.assertEqual(prepare.keywords("Who are you?"), ["who", "are", "you"])
        self.assertEqual(len(prepare.keywords(" ".join("term" + str(i) for i in range(30)))), 20)

    def test_locomo_excludes_bad_labels_without_changing_turns(self):
        row = {"sample_id": "fixture", "conversation": {"session_2": [{"speaker": "A", "dia_id": "D2:1", "text": "later"}],
                "session_1": [{"speaker": "B", "dia_id": "D1:1", "text": "first"}]}, "qa": [
            {"question": "Which invoice?", "category": 1, "evidence": ["D1:1"]},
            {"question": "Which invoice?", "category": 1, "evidence": ["D1:1, D2:1"]},
            {"question": "Which invoice?", "category": 1, "evidence": ["D9:1"]},
            {"question": "Which invoice?", "category": 5, "evidence": []}]}
        corpora, excluded = prepare.locomo([row])
        self.assertEqual([e["text"] for e in corpora[0]["events"]], ["B: first", "A: later"])
        self.assertEqual(len(corpora[0]["queries"]), 1)
        self.assertEqual([e["reason"] for e in excluded], ["noncanonical evidence ID", "missing evidence target", "adversarial category"])

    def test_lme_keeps_distractors_and_takes_only_explicit_labels(self):
        row = {"question_id": "q", "question": "Which invoice?", "question_type": "single-session-user",
               "haystack_session_ids": ["noise", "evidence"], "haystack_sessions": [
                   [{"role": "user", "content": "distractor"}],
                   [{"role": "assistant", "content": "answer", "has_answer": True}]]}
        corpora, excluded = prepare.longmemeval([row])
        self.assertEqual(len(corpora[0]["events"]), 2)
        self.assertEqual(corpora[0]["queries"][0]["gold"], ["longmemeval-s/q/1/0"])
        self.assertEqual(excluded, [])


if __name__ == "__main__":
    unittest.main()
