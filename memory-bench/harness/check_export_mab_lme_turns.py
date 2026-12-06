#!/usr/bin/env python3
"""Self-check of export_mab_lme_turns.py (C12, #278) on synthetic samples: no dataset, no network.

Checks that turns keep the context's order and chat times, that a question's gold is the has_answer
turns of its metadata sessions found in the context, that a session the context lacks is counted
and gives no gold, that other sources are skipped, and that a context without chat times is refused.

    python3 check_export_mab_lme_turns.py
"""
import export_mab_lme_turns as e


def session(*turns):
    return [{"role": r, "content": c, **({"has_answer": True} if a else {})} for r, c, a in turns]


def plain(s):
    return [{"role": t["role"], "content": t["content"]} for t in s]


def sample(context_pairs, haystacks, answers, source=e.SOURCE):
    return {
        "context": repr(context_pairs),
        "questions": [f"q{i}?" for i in range(len(haystacks))],
        "answers": answers,
        "metadata": {
            "source": source,
            "haystack_sessions": haystacks,
            "question_ids": [f"id{i}" for i in range(len(haystacks))],
            "question_types": ["single-session-user"] * len(haystacks),
            "question_dates": ["2023/05/10 (Wed) 09:00"] * len(haystacks),
        },
    }


a = session(("user", "my dog is rexford", True), ("assistant", "nice", False))
b = session(("user", "hello", False), ("assistant", "I work at globex", True))
missing = session(("user", "never in the context", True))
pairs = ["Chat Time: 2023/05/02 (Tue) 10:00", plain(b), "Chat Time: 2023/05/01 (Mon) 10:00", plain(a)]
doc = e.export([
    sample(pairs, [[a], [b], [missing]], [["rexford"], ["globex", "Globex"], ["x"]]),
    sample(pairs, [[a]], [["y"]], source="ruler_qa1_197K"),
])
assert doc["revision"] == "7ea066982b140a19337e17e60d45d4076e042faf"
assert len(doc["contexts"]) == 1, doc["contexts"]
ctx = doc["contexts"][0]
assert ctx["id"] == "ar0"
assert [t["id"] for t in ctx["turns"]] == ["s0#0", "s0#1", "s1#0", "s1#1"]
assert ctx["turns"][0]["content"] == "hello" and ctx["turns"][0]["time"] == "2023/05/02 (Tue) 10:00"
assert ctx["turns"][2]["time"] == "2023/05/01 (Mon) 10:00"
q = ctx["questions"]
assert q[0]["gold"] == ["s1#0"], q[0]
assert q[1]["gold"] == ["s0#1"] and q[1]["answer"] == "globex" and q[1]["answersDistinct"] == 2, q[1]
assert q[2]["gold"] == [] and ctx["metadataSessionsUnmatched"] == 1
t = doc["totals"]
assert t == dict(contexts=1, sessions=2, turns=4, questions=3, questionsWithoutGold=1,
                 metadataSessions=3, metadataSessionsUnmatched=1, goldTurns=2), t

try:
    e.export([sample(["no time here", plain(a)], [[a]], [["x"]])])
except SystemExit as refused:
    assert "chat time" in str(refused)
else:
    raise AssertionError("a context without chat times was accepted")
print("check_export_mab_lme_turns: ok")
