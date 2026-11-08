#!/usr/bin/env python3
"""The LoCoMo protocol our judged arm runs, lifted from the benchmarks' own code, not retyped.

    python3 locomo_protocol.py build    # (re)generate locomo_protocol.json
    python3 locomo_protocol.py check    # fail unless locomo_protocol.json matches the sources

Two sources (see longmemeval-style provenance in locomo_upstream/PROVENANCE.md):

- LoCoMo (snap-research/locomo @ 3eb6f2c5, CC BY-NC 4.0). Its code is NOT in this repository; the
  reference clone is read at $LOCOMO_REF (default ../../../memory-research/reference_repos/locomo,
  relative to this file). The prompt strings are string constants found by parsing
  task_eval/gpt_utils.py; the scoring rules are described in words and re-implemented in
  locomo_scoring.py, which the smoke cross-checks against the clone's own functions.
- The Mem0 paper's LLM judge (mem0ai/mem0 @ aae5989e, Apache-2.0): llm_judge.py is copied verbatim
  into locomo_upstream/mem0/ and its ACCURACY_PROMPT is read by parsing that copy.

`check` verifies the digests of the in-repo copies, re-extracts from the clone when it is present
(and only warns when it is not, so a checkout without the clone still passes), and compares the
result with locomo_protocol.json.
"""

import ast
import hashlib
import json
import os
import sys

import home_paths

HERE = os.path.dirname(os.path.abspath(__file__))
UPSTREAM = os.path.join(HERE, "locomo_upstream")
OUT = os.path.join(HERE, "locomo_protocol.json")
LOCOMO_REF = os.environ.get("LOCOMO_REF", os.path.normpath(os.path.join(HERE, "../../../memory-research/reference_repos/locomo")))
LOCOMO_COMMIT = "3eb6f2c585f5e1699204e3c3bdf7adc5c28cb376"
MEM0_COMMIT = "aae5989e78a6188b3b047c104d960c9ad0927e75"
SHA256_IN_REPO = {
    "mem0/llm_judge.py": "ac2e242f6ea0b817ba1b229ff9e5271f6846b7b8a9aefa8a5a5a81ea58df3b3c",
    "mem0/evals.py": "26ceb5a177a7523a58e8894b9b73b0b8c034a258a3c67090b75db40068dbebc9",
}
SHA256_CLONE = {
    "task_eval/gpt_utils.py": "5fc977375878199735acd28fba5ae6f4d657fa0e000c0d2918a90c07b6035793",
    "task_eval/evaluation.py": "8e3be5d57ff2ff9ec5cd05939592f468c5f3f1fd95d13e431932bdf6bf0fd6fd",
}


def constants(path):
    tree = ast.parse(open(path, encoding="utf-8").read())
    return [n.value for n in ast.walk(tree) if isinstance(n, ast.Constant) and isinstance(n.value, str)]


def one(consts, prefix, contains=()):
    hits = sorted({c for c in consts if c.startswith(prefix) and all(x in c for x in contains)})
    if len(hits) != 1:
        raise SystemExit(f"expected exactly one constant starting with {prefix!r} containing {contains}, found {len(hits)}")
    return hits[0]


def exact(consts, value):
    if value not in consts:
        raise SystemExit(f"expected the constant {value!r} in the source")
    return value


def sha(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def digests_ok(root, table):
    return [f"{name}: {sha(os.path.join(root, name))} != {want}" for name, want in table.items()
            if not os.path.exists(os.path.join(root, name)) or sha(os.path.join(root, name)) != want]


def build(require_clone):
    bad = digests_ok(UPSTREAM, SHA256_IN_REPO)
    if bad:
        raise SystemExit("in-repo upstream copies changed; update PROVENANCE.md and SHA256_IN_REPO first:\n  " + "\n  ".join(bad))
    judge = constants(os.path.join(UPSTREAM, "mem0", "llm_judge.py"))
    protocol = {
        "source": {
            "locomo": {"repo": "https://github.com/snap-research/locomo", "commit": LOCOMO_COMMIT, "license": "CC BY-NC 4.0",
                       "in_repository": False, "files": SHA256_CLONE},
            "mem0_judge": {"repo": "https://github.com/mem0ai/mem0", "commit": MEM0_COMMIT, "license": "Apache-2.0",
                           "in_repository": True, "files": SHA256_IN_REPO, "paper": "arXiv 2504.19413 Appendix A"},
            "generated_by": "locomo_protocol.py build",
        },
        "dataset": {
            "file": "locomo10.json",
            "url": f"https://raw.githubusercontent.com/snap-research/locomo/{LOCOMO_COMMIT}/data/locomo10.json",
            "sha256": "79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4",
            "conversations": 10, "questions": 1986,
            "categories": {"1": "multi-hop", "2": "temporal", "3": "open-domain", "4": "single-hop", "5": "adversarial"},
            "category_counts": {"1": 282, "2": 321, "3": 96, "4": 841, "5": 446},
            "category_order_in_locomo_report": [4, 1, 2, 3, 5],
        },
        "ingest": {
            "unit": "one memory per dialog turn, both speakers (LoCoMo's 'dialog' database, prepare_for_rag)",
            "text": "speaker + ' said, \"' + text + '\"' (+ ' and shared ' + blip_caption when the turn has one)",
            "occurredAt": "the session's date_time ('%I:%M %p on %d %B, %Y'), plus the turn index in seconds",
        },
        "reading": {
            "context": "top-k dialogs in retrieval-rank order, one line each: date_time + ': ' + text, joined by '\\n' (get_rag_context, dialog mode)",
            "prompt": "context + '\\n\\n' + QA_PROMPT.format(question), or QA_PROMPT_CAT_5 for category 5 (get_gpt_answers, batch size 1)",
            "question_edits": {
                "2": "question + temporal_suffix",
                "5": "question + adversarial_option_format.format(a, b) with 'Not mentioned in the conversation' and the adversarial option in a random order; the answer key maps a/b back (get_cat_5_answer). LoCoMo's code reads qa['answer'] for the option, but 444 of the 446 category-5 entries in locomo10.json carry only `adversarial_answer`, so the option text is `adversarial_answer` (falling back to `answer`).",
            },
            "completion": {"n": 1, "temperature": 0, "max_tokens": 32},
            "defaults": {"topk_in_locomo_scripts": [5, 10, 25, 50], "locomo_reader": "gpt-3.5-turbo", "locomo_retriever": "dragon"},
            "floor": "OUR construction, LoCoMo has none: CONV_START_PROMPT.format(speaker_a, speaker_b) + '\\n\\n' + QA_PROMPT.format(question), no context",
        },
        "scoring": {
            "locomo_f1": {
                "normalize_answer": "remove commas; lowercase; strip punctuation; drop a/an/the/and as whole words; collapse whitespace",
                "f1_score": "Porter-stemmed token F1 (nltk PorterStemmer) between normalised prediction and gold",
                "by_category": {"1": "comma-split both sides; mean over gold parts of the best f1_score against any prediction part (f1)",
                                "2": "f1_score", "3": "gold = answer.split(';')[0].strip(); f1_score", "4": "f1_score",
                                "5": "1 if 'no information available' or 'not mentioned' in prediction.lower() else 0"},
                "overall": "mean over all questions, categories 1-5 (evaluation_stats.py 'Overall accuracy')",
            },
            "mem0_judge": {
                "prompt_constant": "ACCURACY_PROMPT",
                "model_in_source": "gpt-4o-mini", "model_pinned_here": "gpt-4o-mini-2024-07-18",
                "completion": {"temperature": 0.0, "response_format": {"type": "json_object"}},
                "label_rule": "json label == 'CORRECT' -> 1 else 0",
                "categories": [1, 2, 3, 4], "category_5": "skipped (evals.py)",
                "gold": "str(answer), unprocessed; prediction str(response), unprocessed (evals.py)",
                "overall": "mean over categories 1-4 (1,540 questions); the paper reports 10 judge runs' mean ± sd per method",
            },
        },
        "judge": {"ACCURACY_PROMPT": one(judge, "\nYour task is to label an answer to a question as")},
    }
    clone_ok = os.path.isdir(LOCOMO_REF) and not digests_ok(LOCOMO_REF, SHA256_CLONE)
    if clone_ok:
        g = constants(os.path.join(LOCOMO_REF, "task_eval", "gpt_utils.py"))
        protocol["prompts"] = {
            "QA_PROMPT": one(g, "\nBased on the above context, write an answer in the form of a short phrase"),
            "QA_PROMPT_CAT_5": one(g, "\nBased on the above context, answer the following question."),
            "CONV_START_PROMPT": one(g, "Below is a conversation between two people"),
            "temporal_suffix": one(g, " Use DATE of CONVERSATION"),
            "adversarial_option_format": one(g, " Select the correct answer"),
            "not_mentioned": one(g, "Not mentioned in the conversation"),
            "said_infix": one(g, " said, "),
            "shared_infix": exact(g, " and shared "),  # the RAG form; the full-context form adds '%s.'
            "context_line_sep": "\n",
            "context_date_sep": ": ",
        }
        protocol["source"]["locomo"]["extracted_from_clone_at"] = home_paths.display(LOCOMO_REF)
    elif require_clone:
        raise SystemExit(f"LoCoMo clone not found or changed at {LOCOMO_REF}; set LOCOMO_REF or clone commit {LOCOMO_COMMIT[:12]}")
    return protocol, clone_ok


def main():
    mode = sys.argv[1] if len(sys.argv) > 1 else "check"
    if mode == "build":
        protocol, _ = build(require_clone=True)
        with open(OUT, "w", encoding="utf-8") as f:
            json.dump(protocol, f, indent=2, ensure_ascii=False)
            f.write("\n")
        print(f"wrote {OUT}")
        return 0
    if mode == "check":
        current = json.load(open(OUT, encoding="utf-8"))
        protocol, clone_ok = build(require_clone=False)
        if not clone_ok:
            print(f"warning: LoCoMo clone absent at {LOCOMO_REF}; checking the in-repository judge source only")
            current = {k: v for k, v in current.items() if k != "prompts"}
            current["source"]["locomo"].pop("extracted_from_clone_at", None)
        # Where the clone sat is provenance, not content (the digests above pin the content), and
        # it is shown relative to a named root that differs between checkouts (#197).
        current["source"]["locomo"].pop("extracted_from_clone_at", None)
        protocol["source"]["locomo"].pop("extracted_from_clone_at", None)
        if current != protocol:
            raise SystemExit("locomo_protocol.json does not match the sources; run `locomo_protocol.py build`")
        print("locomo_protocol.json matches " + ("the clone and " if clone_ok else "") + "locomo_upstream/mem0 at " + MEM0_COMMIT[:12])
        return 0
    raise SystemExit(__doc__)


if __name__ == "__main__":
    sys.exit(main())
