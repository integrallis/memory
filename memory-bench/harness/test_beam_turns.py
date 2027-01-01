"""beam_turns.convert on a two-session conversation (#842)."""
import beam_turns


def row():
    return {
        "conversation_id": 7,
        "chat": [
            [{"id": 0, "role": "user", "content": "I use Flask 2.3", "time_anchor": "March-15-2024"},
             {"id": 1, "role": "assistant", "content": "Noted.", "time_anchor": None},
             {"id": 2, "role": "user", "content": "   ", "time_anchor": None}],
            [{"id": 3, "role": "user", "content": "Moved to Flask 3.0", "time_anchor": None},
             {"id": 4, "role": "user", "content": "Deadline is May 1", "time_anchor": "April-05-2024"}],
        ],
        "probing_questions": str({
            "abstention": [{"question": "What is my dog called?"}],
            "knowledge_update": [{"question": "Which Flask version?",
                                  "source_chat_ids": "{'original_info': [0], 'updated_info': [3]}"}],
            "information_extraction": [{"question": "When is the deadline?", "source_chat_ids": "[[4], 99]"},
                                       {"question": "Nothing resolves", "source_chat_ids": "[2]"}],
        }),
    }


def test_turns_gold_and_times():
    counts = {k: 0 for k in ("turns", "questions", "scored", "abstention_skipped",
                             "without_resolvable_gold", "unresolved_gold_ids", "empty_messages_dropped",
                             "messages_without_time", "sessions_without_anchor",
                             "sessions_anchor_carried_back")}
    [h] = beam_turns.convert([row()], counts)
    ids = [t["id"] for t in h["turns"]]
    assert ids == ["m0", "m1", "m3", "m4"]
    times = {t["id"]: t["time"] for t in h["turns"]}
    assert times["m0"] == "2024-03-15T00:00:00Z"
    assert times["m1"] == "2024-03-15T00:00:01Z"
    # A session whose anchor comes later carries it back to its start.
    assert times["m3"] == "2024-04-05T00:00:00Z"
    assert times["m4"] == "2024-04-05T00:00:01Z"
    assert h["turns"][0]["text"] == "user: I use Flask 2.3"
    queries = {q["text"]: q for q in h["queries"]}
    assert set(queries) == {"Which Flask version?", "When is the deadline?"}
    assert queries["Which Flask version?"]["gold"] == ["m0", "m3"]
    assert queries["When is the deadline?"]["gold"] == ["m4"]
    assert all(q["askedAt"] == "2024-04-06T00:00:00Z" for q in h["queries"])
    assert counts == {"turns": 4, "questions": 4, "scored": 2, "abstention_skipped": 1,
                      "without_resolvable_gold": 1, "unresolved_gold_ids": 2,
                      "empty_messages_dropped": 1, "messages_without_time": 0,
                      "sessions_without_anchor": 0, "sessions_anchor_carried_back": 1}
