#!/usr/bin/env python3
"""Self-check for run_beam.py (#82) on a synthetic conversation: anchors carried forward within a
session, pairs built from user+assistant exchanges, questions read from every type with their
rubric, and the ported prompt builders rendering the suite's templates. No network, no model.

    python3 check_beam_runner.py
"""

import sys

import run_beam as rb


def main():
    conversation = {
        "conversation_id": "7",
        "chat": [
            [{"role": "user", "content": "u0", "time_anchor": "March-15-2024"}, {"role": "assistant", "content": "a0", "time_anchor": None},
             {"role": "user", "content": "u1", "time_anchor": None}, {"role": "assistant", "content": "a1", "time_anchor": None}],
            [{"role": "user", "content": "u2", "time_anchor": "April-02-2024"}, {"role": "assistant", "content": "a2", "time_anchor": None},
             {"role": "assistant", "content": "a3", "time_anchor": None}],
        ],
        "probing_questions": {"abstention": [{"question": "q?", "ideal_response": "no info", "rubric": ["n1", "n2"], "difficulty": "easy"}],
                              "event_ordering": [{"question": "order?", "rubric": {"nuggets": [{"description": "e1"}, {"description": "e2"}]}}]},
    }
    turns = rb.turns_of(conversation)
    assert [t["content"] for t in turns] == ["u0", "a0", "u1", "a1", "u2", "a2", "a3"]
    assert turns[3]["when"].month == 3 and turns[3]["when"].day == 15, "the anchor is carried forward within the session"
    assert turns[4]["when"].month == 4, "a new session starts from its own anchor"
    pairs = rb.units_of(turns, "pair")
    assert [u["text"] for u in pairs] == ["user: u0\nassistant: a0", "user: u1\nassistant: a1", "user: u2\nassistant: a2", "assistant: a3"], pairs
    assert pairs[0]["when"].month == 3 and pairs[2]["when"].month == 4
    assert len(rb.units_of(turns, "turn")) == 7
    qs = rb.questions_of(conversation)
    assert [q["question_type"] for q in qs] == ["abstention", "event_ordering"]
    assert qs[0]["rubric"] == ["n1", "n2"] and qs[1]["rubric"] == ["e1", "e2"], "rubric nuggets from a list or a nuggets dict"
    assert rb.parse_anchor("March-15-2024").year == 2024 and rb.parse_anchor("nonsense") is None and rb.parse_anchor(None) is None
    prompt = rb.answer_prompt("q?", [{"memory": "later", "created_at": "2024-04-02T00:00:00Z"}, {"memory": "earlier", "created_at": "2024-03-15T00:00:00Z"}])
    assert "1. [2024-03-15] earlier" in prompt and "2. [2024-04-02] later" in prompt and "QUESTION: q?" in prompt, "oldest first, dated lines"
    assert "(No memories available)" in rb.answer_prompt("q?", [])
    nugget = rb.nugget_prompt("q?", "n1", "the answer")
    assert "RUBRIC CRITERION:\nn1" in nugget and "LLM RESPONSE:\nthe answer" in nugget, nugget[:300]
    assert "{{" not in nugget and '{"score"' in nugget, "the JSON format line renders with single braces"
    align = rb.alignment_prompt("ev", ["e1", "e2"])
    assert "0. e1" in align and "1. e2" in align and '{"index": <integer>' in align
    assert "RESPONSE:\nthe answer" in rb.extraction_prompt("the answer")
    print("check_beam_runner: ok")
    return 0


if __name__ == "__main__":
    sys.exit(main())
