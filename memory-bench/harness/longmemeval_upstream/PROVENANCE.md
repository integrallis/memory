# LongMemEval upstream files, verbatim

Copied unchanged from https://github.com/xiaowu0162/LongMemEval at commit
`9e0b455f4ef0e2ab8f2e582289761153549043fc` (main, 2026-05-11), MIT License (Di Wu, 2024; `LICENSE`
beside them). They are here so that the judge prompts, the reading prompts and the metric definitions
our `run_longmemeval.py` uses can be checked against the benchmark's own code without a network, and
so that the benchmark's own `evaluate_qa.py` can be run on our hypotheses as an independent judge.

| file | upstream path | sha256 |
|---|---|---|
| `evaluate_qa.py` | `src/evaluation/evaluate_qa.py` | `ecce9c4c79dc89d99534ac17b383a5cbb5b9f0c69ee98adaf0684742e3d95251` |
| `print_qa_metrics.py` | `src/evaluation/print_qa_metrics.py` | `e9283933a0cefb7a0ded7365e436ae3d1be5aac41853325e6155d83bf07607f0` |
| `run_generation.py` | `src/generation/run_generation.py` | `4f1eb3c69d7ad40f04065b9c0bc86f6582441018fc6ff751d162d66c95baf672` |
| `LICENSE` | `LICENSE` | `d3c4b9aa54759df6ded337978a6f3b55b75615e5e4525c3b82d7e2627d4b9732` |

`../lme_protocol.json` is **generated** from these files by `../lme_protocol.py build` (string
constants taken from the parsed source, never retyped) and `../lme_protocol.py check` fails if the
JSON and the files disagree or the files' digests change. The judge model the benchmark fixes is
`gpt-4o-2024-08-06` (`evaluate_qa.py` `model_zoo`; `print_qa_metrics.py` asserts it).

Dataset: `longmemeval_s_cleaned.json` from https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned
(the release the README names), sha256 `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`,
500 questions, 30 abstention (`_abs`) among them.
