#!/usr/bin/env python3
"""The LongMemEval protocol our judged arm runs, lifted from the benchmark's own code, not retyped.

    python3 lme_protocol.py build    # (re)generate lme_protocol.json from longmemeval_upstream/
    python3 lme_protocol.py check    # fail unless lme_protocol.json matches the upstream files

Every prompt string is a constant found by parsing the upstream Python files (longmemeval_upstream/,
commit 9e0b455f, see PROVENANCE.md there) and selected by a distinctive prefix. A hand transcription
can drop a trailing space or a newline and silently judge under a different prompt; this cannot.
"""

import ast
import hashlib
import json
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
UPSTREAM = os.path.join(HERE, "longmemeval_upstream")
OUT = os.path.join(HERE, "lme_protocol.json")
COMMIT = "9e0b455f4ef0e2ab8f2e582289761153549043fc"
SHA256 = {
    "evaluate_qa.py": "ecce9c4c79dc89d99534ac17b383a5cbb5b9f0c69ee98adaf0684742e3d95251",
    "print_qa_metrics.py": "e9283933a0cefb7a0ded7365e436ae3d1be5aac41853325e6155d83bf07607f0",
    "run_generation.py": "4f1eb3c69d7ad40f04065b9c0bc86f6582441018fc6ff751d162d66c95baf672",
}


def constants(path):
    tree = ast.parse(open(path, encoding="utf-8").read())
    return [n.value for n in ast.walk(tree) if isinstance(n, ast.Constant) and isinstance(n.value, str)]


def one(consts, prefix, contains=()):
    # The same literal may appear in two branches (the session block does); identical copies are one.
    hits = sorted({c for c in consts if c.startswith(prefix) and all(x in c for x in contains)})
    if len(hits) != 1:
        raise SystemExit(f"expected exactly one constant starting with {prefix!r} containing {contains}, found {len(hits)}")
    return hits[0]


def digests_ok():
    bad = []
    for name, want in SHA256.items():
        got = hashlib.sha256(open(os.path.join(UPSTREAM, name), "rb").read()).hexdigest()
        if got != want:
            bad.append(f"{name}: {got} != {want}")
    return bad


def build():
    bad = digests_ok()
    if bad:
        raise SystemExit("upstream files changed; update PROVENANCE.md and SHA256 first:\n  " + "\n  ".join(bad))
    ev = constants(os.path.join(UPSTREAM, "evaluate_qa.py"))
    gen = constants(os.path.join(UPSTREAM, "run_generation.py"))
    judge_common = "I will give you a question, a correct answer, and a response from a model."
    protocol = {
        "source": {"repo": "https://github.com/xiaowu0162/LongMemEval", "commit": COMMIT, "files": SHA256,
                   "generated_by": "lme_protocol.py build"},
        "dataset": {
            "file": "longmemeval_s_cleaned.json",
            "url": "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_s_cleaned.json",
            "sha256": "d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442",
            "questions": 500, "abstention": 30,
            "question_types": ["single-session-user", "single-session-preference", "single-session-assistant",
                               "multi-session", "temporal-reasoning", "knowledge-update"],
        },
        # The oracle split: the same 500 questions with only their evidence sessions as the haystack
        # (1.9 sessions and 11 user turns per question against 244.8 in S). A control, never a headline:
        # a number on it says how far retrieval difficulty is removed, which is what one vendor's
        # 96.2 was measured on (#78, G12). Pinned to the revision read on 2026-11-02.
        "dataset_oracle": {
            "file": "longmemeval_oracle.json",
            "url": "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/98d7416c24/longmemeval_oracle.json",
            "sha256": "821a2034d219ab45846873dd14c14f12cfe7776e73527a483f9dac095d38620c",
            "questions": 500, "abstention": 30, "control": True,
        },
        "judge": {
            "model": one(ev, "gpt-4o-2024-08-06"),
            "completion": {"n": 1, "temperature": 0, "max_tokens": 10},
            "label_rule": "'yes' in response.lower()",
            "abstention_rule": "'_abs' in question_id",
            "templates": {},  # filled below
        },
        "reading": {
            "templates": {
                "cot": one(gen, "I will give you several history chats between you and a user. Please answer the question based on the relevant chat history. Answer the question step by step"),
                "direct": one(gen, "I will give you several history chats between you and a user. Please answer the question based on the relevant chat history.\n\n\n"),
                "no_retrieval": "{}",
                "no_retrieval_cot_suffix": one(gen, "Answer step by step."),
                "con_note": one(gen, "I will give you a chat history between you and a user, as well as a question from the user."),
            },
            "session_block": one(gen, "\n### Session {}:\nSession Date: {}\nSession Content:\n{}\n"),
            "json_session_prefix": "\n",
            "nl_turn_format": one(gen, "\n\n{}: {}"),
            "completion": {"n": 1, "temperature": 0, "max_tokens": "gen_length"},
            "gen_length": {"cot": 800, "direct": 500},
            "context_rule": "max_retrieval_length = model_max_length - gen_length - 1000 tokens of o200k_base; "
                            "history_string truncated to it (run_generation.py main)",
            "model_max_length": {"gpt-4o-mini-2024-07-18": 128000, "gpt-4o-2024-08-06": 128000},
            "defaults": {"topk_context": 50, "history_format": "json", "useronly": False,
                         "reading_method": "con (cot=true, con=false)"},
            "turn_retrieval": "run_retrieval.py process_item_flat_index: at turn granularity only USER turns are "
                              "indexed, by content; run_generation.py flat-turn expands a retrieved turn into "
                              "the round (the turn and the following one) and sorts rounds by session date",
        },
        "metrics": {
            "per_type": "mean label per question_type",
            "task_averaged": "mean of the six per-type means (print_qa_metrics.py)",
            "overall": "mean label over all 500",
            "abstention": "mean label over the 30 _abs questions",
        },
    }
    # Judge templates: the three types sharing one template are listed separately so a caller indexes
    # by question_type without knowing the sharing.
    shared = one(ev, judge_common, ("If the response only contains a subset of the information required by the answer, answer no. \n\n",))
    temporal = one(ev, judge_common, ("do not penalize off-by-one errors",))
    update = one(ev, judge_common, ("some previous information along with an updated answer",))
    preference = one(ev, "I will give you a question, a rubric for desired personalized response")
    abstention = one(ev, "I will give you an unanswerable question, an explanation, and a response from a model.")
    protocol["judge"]["templates"] = {
        "single-session-user": shared, "single-session-assistant": shared, "multi-session": shared,
        "temporal-reasoning": temporal, "knowledge-update": update, "single-session-preference": preference,
        "abstention": abstention,
    }
    return protocol


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "check"
    protocol = build()
    if mode == "build":
        with open(OUT, "w", encoding="utf-8") as f:
            json.dump(protocol, f, indent=2, ensure_ascii=False)
            f.write("\n")
        print(f"wrote {OUT}")
        return 0
    if mode == "check":
        current = json.load(open(OUT, encoding="utf-8"))
        if current != protocol:
            raise SystemExit("lme_protocol.json does not match the upstream files; run `lme_protocol.py build`")
        print("lme_protocol.json matches longmemeval_upstream/ at commit " + COMMIT[:12])
        return 0
    raise SystemExit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
