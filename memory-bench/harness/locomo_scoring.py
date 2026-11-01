#!/usr/bin/env python3
"""LoCoMo's own answer scoring, re-implemented from task_eval/evaluation.py (snap-research/locomo @
3eb6f2c5, CC BY-NC 4.0 — the file itself is not in this repository; see locomo_upstream/PROVENANCE.md).

The functions mirror the upstream ones name for name so the smoke can import both and compare them on
the same inputs:

- normalize_answer: remove commas, lowercase, strip punctuation, drop a/an/the/and, collapse spaces
- f1_score: token F1 over Porter-stemmed tokens
- f1: category-1 multi-answer rule — split both sides on commas, mean over gold parts of the best
  f1_score against any prediction part
- score(category, prediction, gold): the per-category dispatch of eval_question_answering, including
  the category-3 ';' rule and the category-5 phrase rule

`regex.sub(r'\\b(a|an|the|and)\\b', ' ', text)` upstream uses the third-party `regex` module; `re`
gives the same result for this ASCII pattern, which the smoke's cross-check confirms on the data.
"""

import re
import string
from collections import Counter

from nltk.stem import PorterStemmer

_ps = PorterStemmer()


def normalize_answer(s):
    s = s.replace(",", "")

    def remove_articles(text):
        return re.sub(r"\b(a|an|the|and)\b", " ", text)

    def white_space_fix(text):
        return " ".join(text.split())

    def remove_punc(text):
        exclude = set(string.punctuation)
        return "".join(ch for ch in text if ch not in exclude)

    def lower(text):
        return text.lower()

    return white_space_fix(remove_articles(remove_punc(lower(s))))


def f1_score(prediction, ground_truth):
    prediction_tokens = [_ps.stem(w) for w in normalize_answer(prediction).split()]
    ground_truth_tokens = [_ps.stem(w) for w in normalize_answer(ground_truth).split()]
    common = Counter(prediction_tokens) & Counter(ground_truth_tokens)
    num_same = sum(common.values())
    if num_same == 0:
        return 0
    precision = 1.0 * num_same / len(prediction_tokens)
    recall = 1.0 * num_same / len(ground_truth_tokens)
    return (2 * precision * recall) / (precision + recall)


def f1(prediction, ground_truth):
    predictions = [p.strip() for p in prediction.split(",")]
    ground_truths = [g.strip() for g in ground_truth.split(",")]
    scores = [max([f1_score(p, gt) for p in predictions]) for gt in ground_truths]
    return sum(scores) / len(scores)


def score(category, prediction, answer):
    """eval_question_answering's per-question rule. `answer` is the dataset's `answer` field (any type)."""
    answer = str(answer)
    if category == 3:
        answer = answer.split(";")[0].strip()
    output = prediction
    if category in (2, 3, 4):
        return float(f1_score(output, answer))
    if category == 1:
        return float(f1(output, answer))
    if category == 5:
        low = output.lower()
        return 1.0 if ("no information available" in low or "not mentioned" in low) else 0.0
    raise ValueError(f"unknown category {category}")


def cat5_answer(model_prediction, answer_key):
    """get_cat_5_answer: map a bare 'a'/'b' or '(a)'/'(b)' choice back to the option text."""
    model_prediction = model_prediction.strip().lower()
    if len(model_prediction) == 1:
        return answer_key["a"] if "a" in model_prediction else answer_key["b"]
    if len(model_prediction) == 3:
        return answer_key["a"] if "(a)" in model_prediction else answer_key["b"]
    return model_prediction
