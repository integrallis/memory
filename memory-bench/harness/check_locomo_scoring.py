#!/usr/bin/env python3
"""Cross-check locomo_scoring.py against LoCoMo's own evaluation.py on real predictions.

    python3 check_locomo_scoring.py <results_LoCoMo-10_*.json> <path/to/locomo/task_eval/evaluation.py>

The upstream file is imported from the reference clone (CC BY-NC 4.0; not in this repository) with
its heavy, unused imports stubbed (bert_score, rouge). Every scored row of the results file is
re-scored with the upstream functions under the upstream dispatch (eval_question_answering's rules)
and compared with the harness's `locomo_f1`. Any difference is a harness defect; exit 1.
"""
import importlib.util
import json
import sys
import types

import locomo_scoring


def load_upstream(path):
    for name in ("bert_score", "rouge"):
        if name not in sys.modules:
            stub = types.ModuleType(name)
            stub.score = lambda *a, **k: (None, None, [0.0])
            stub.Rouge = object
            sys.modules[name] = stub
    spec = importlib.util.spec_from_file_location("locomo_evaluation", path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def upstream_score(up, category, prediction, answer):
    answer = str(answer)
    if category == 3:
        answer = answer.split(";")[0].strip()
    if category in (2, 3, 4):
        return float(up.f1_score(prediction, answer))
    if category == 1:
        return float(up.f1(prediction, answer))
    if category == 5:
        low = prediction.lower()
        return 1.0 if ("no information available" in low or "not mentioned" in low) else 0.0
    raise ValueError(category)


def main():
    results, upstream_path = sys.argv[1], sys.argv[2]
    up = load_upstream(upstream_path)
    rows = [r for r in json.load(open(results, encoding="utf-8"))["rows"] if not r.get("failed")]
    diffs = []
    for r in rows:
        ours = locomo_scoring.score(r["category"], r["prediction"], r["answer"])
        theirs = upstream_score(up, r["category"], r["prediction"], r["answer"])
        if abs(ours - theirs) > 1e-9 or abs(ours - r["locomo_f1"]) > 1e-9:
            diffs.append((r["question_id"], r["category"], ours, theirs, r["locomo_f1"]))
        if (r["category"] != 5) and up.normalize_answer(r["prediction"]) != locomo_scoring.normalize_answer(r["prediction"]):
            diffs.append((r["question_id"], "normalize", up.normalize_answer(r["prediction"]), locomo_scoring.normalize_answer(r["prediction"])))
    print(f"compared {len(rows)} scored rows against upstream evaluation.py: {len(diffs)} difference(s)")
    for d in diffs[:20]:
        print("  ", d)
    return 1 if diffs else 0


if __name__ == "__main__":
    sys.exit(main())
