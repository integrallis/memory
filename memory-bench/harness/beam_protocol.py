#!/usr/bin/env python3
"""BEAM's protocol, read from the mem0 benchmark suite at a pinned commit and written to
`beam_protocol.json` (W1.11, #82). Nothing here is retyped: the question types, the answer prompt,
the judge prompts and the scoring rules come out of the clone by parsing, with the files' digests,
and `check` fails when the clone and the json disagree.

    python3 beam_protocol.py build --clone <memory-benchmarks clone>
    python3 beam_protocol.py check --clone <clone>

What the suite does (read at `benchmarks/beam/run.py` and `prompts.py`, `common/metrics.py`):
- data: HF `Mohammadta/BEAM` (100K / 500K / 1M splits) and `Mohammadta/BEAM-10M`, CC BY-SA 4.0;
  a row is one conversation: `chat` (sessions of messages with `role`, `content`, `time_anchor`)
  and `probing_questions` (ten types, each with `question`, `ideal_response`, `rubric` nuggets);
- answering: `get_beam_answer_generation_prompt(question, memories, top_k)`, the top-k memories
  retrieved for the question (the suite's platform runs read 200);
- judging: one call per rubric nugget (`get_beam_nugget_judge_prompt`), a score in {0, 0.5, 1}
  clamped, the question's score is the nugget mean; `event_ordering` instead extracts events from
  the answer, aligns each to a rubric nugget and takes Kendall tau-b against the rubric order;
- metrics: pass = score >= 0.5; accuracy = share passed; avg_score = mean score; by question type
  and overall, at each retrieval cutoff.

The CC BY-SA data never enters this repository: it is downloaded at run time to the box, and a
result keeps question ids, scores and verdicts, never the chat text.
"""

import argparse
import ast
import hashlib
import json
import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "beam_protocol.json")
EXPECTED_COMMIT = "4b61c5d"
FILES = ("benchmarks/beam/prompts.py", "benchmarks/beam/run.py", "benchmarks/common/metrics.py")


def sha256_file(path):
    return hashlib.sha256(open(path, "rb").read()).hexdigest()


def constants(path):
    """Top-level string and dict constants of a module, by name, without importing it."""
    tree = ast.parse(open(path, encoding="utf-8").read())
    out = {}
    for node in tree.body:
        if isinstance(node, ast.Assign) and len(node.targets) == 1 and isinstance(node.targets[0], ast.Name):
            try:
                out[node.targets[0].id] = ast.literal_eval(node.value)
            except (ValueError, SyntaxError):
                pass
    return out


def function_source(path, name):
    src = open(path, encoding="utf-8").read()
    tree = ast.parse(src)
    for node in tree.body:
        if isinstance(node, (ast.FunctionDef, ast.AsyncFunctionDef)) and node.name == name:
            return ast.get_source_segment(src, node)
    raise SystemExit(f"{name} not found in {path}")


def build(clone):
    commit = subprocess.run(["git", "-C", clone, "rev-parse", "--short", "HEAD"], capture_output=True, text=True, check=True).stdout.strip()
    if not commit.startswith(EXPECTED_COMMIT):
        raise SystemExit(f"clone is at {commit}, expected {EXPECTED_COMMIT}")
    prompts = constants(os.path.join(clone, "benchmarks/beam/prompts.py"))
    run = constants(os.path.join(clone, "benchmarks/beam/run.py"))
    protocol = {
        "source": {"repo": "https://github.com/mem0ai/memory-benchmarks", "commit": commit, "license": "Apache-2.0",
                   "files": {f: sha256_file(os.path.join(clone, f)) for f in FILES}, "generated_by": "beam_protocol.py build"},
        "dataset": {
            "license": "CC BY-SA 4.0 (data stays outside this repository; downloaded at run time)",
            "splits": {"100K": {"repo": run["HF_DATASET_NAME"], "revision": "3205395e89", "file": "data/100K-00000-of-00001.parquet"},
                       "500K": {"repo": run["HF_DATASET_NAME"], "revision": "3205395e89", "file": "data/500K-00000-of-00001.parquet"},
                       "1M": {"repo": run["HF_DATASET_NAME"], "revision": "3205395e89", "file": "data/1M-00000-of-00001.parquet"},
                       "10M": {"repo": run["HF_DATASET_10M"], "revision": "9b2096193f", "files": ["data/10M-00000-of-00002.parquet", "data/10M-00001-of-00002.parquet"]}},
            "split_map": run.get("HF_SPLIT_MAP"),
            "row": "one conversation: chat (sessions of messages: role, content, time_anchor, index, id) and probing_questions (type -> list of question, ideal_response, rubric, difficulty)",
        },
        "question_types": prompts["BEAM_QUESTION_TYPES"],
        "answer_prompt": prompts["ANSWER_GENERATION_PROMPT"],
        "judge_prompt": prompts["JUDGE_PROMPT"],
        "judge_system_prompt": prompts["BEAM_JUDGE_SYSTEM_PROMPT"],
        "prompt_functions": {name: function_source(os.path.join(clone, "benchmarks/beam/prompts.py"), name)
                             for name in ("get_beam_answer_generation_prompt", "get_beam_nugget_judge_prompt",
                                          "get_beam_fact_extraction_prompt", "get_beam_event_alignment_prompt")},
        "ingest": {"chunk_size": run.get("CHUNK_SIZE"), "note": "run.py batch_to_chunks groups turns into chunks of CHUNK_SIZE turns before adding them to the memory system"},
        "scoring": {
            "nugget_scores": [0.0, 0.5, 1.0], "question_score": "mean of nugget scores (clamped to {0, 0.5, 1})",
            "pass_threshold": 0.5, "accuracy": "share of questions with score >= pass_threshold, x100", "avg_score": "mean question score",
            "event_ordering": "events extracted from the answer (fact extraction prompt), each aligned to a rubric nugget (alignment prompt), Kendall tau-b of the predicted indices against range(len(rubric))",
            "functions": {name: function_source(os.path.join(clone, "benchmarks/common/metrics.py"), name)
                          for name in ("compute_group_metrics", "compute_overall_metrics", "compute_kendall_tau_b")},
            "cutoffs_platform_runs": ["top_200"],
        },
        "vendor_runs": {"answerer_model": "gpt-5", "judge_model": "gpt-5", "note": "results/platform/beam_1m_results.json and beam_10m_results.json metadata; self-reported"},
    }
    with open(OUT, "w", encoding="utf-8") as f:
        json.dump(protocol, f, indent=2, ensure_ascii=False)
    print(f"wrote {OUT}: commit {commit}, {len(protocol['question_types'])} question types, chunk_size {protocol['ingest']['chunk_size']}")


def check(clone):
    protocol = json.load(open(OUT, encoding="utf-8"))
    bad = [f for f, want in protocol["source"]["files"].items() if sha256_file(os.path.join(clone, f)) != want]
    commit = subprocess.run(["git", "-C", clone, "rev-parse", "--short", "HEAD"], capture_output=True, text=True).stdout.strip()
    if bad or not commit.startswith(protocol["source"]["commit"]):
        print(f"beam_protocol.json DIFFERS from the clone @ {commit}: {bad or 'commit'}")
        return 1
    print(f"beam_protocol.json matches the clone @ {commit}")
    return 0


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("mode", choices=["build", "check"])
    ap.add_argument("--clone", default=os.path.join(HERE, "..", "..", "..", "memory-research", "reference_repos", "memory-benchmarks"))
    args = ap.parse_args()
    return build(args.clone) or 0 if args.mode == "build" else check(args.clone)


if __name__ == "__main__":
    sys.exit(main())
