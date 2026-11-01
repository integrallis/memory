# LoCoMo protocol sources

Two upstream sources define the W1.3 arm. Only one of them may be copied into this repository.

**LoCoMo itself** — https://github.com/snap-research/locomo, commit
`3eb6f2c585f5e1699204e3c3bdf7adc5c28cb376` (main, 2024-08-13), licensed **CC BY-NC 4.0**. Its code and
data are therefore **not** copied here: the reference clone lives outside the repository
(`projects/memory-research/reference_repos/locomo`) and the dataset is cached outside it
(`projects/memory-datasets/cache/locomo10.json`, sha256
`79fa87e90f04081343b8c8debecb80a9a6842b76a7aa537dc9fdf651ea698ff4`, 2,805,274 bytes). The few prompt
strings and formatting rules the arm needs are extracted from the clone by `../locomo_protocol.py build`
into `../locomo_protocol.json` (string constants from the parsed source, with the licence and commit
recorded beside them), and `../locomo_protocol.py check` re-extracts and compares whenever the clone
is present. Files read, with their digests at that commit:

| upstream path | sha256 | used for |
|---|---|---|
| `task_eval/gpt_utils.py` | `5fc977375878199735acd28fba5ae6f4d657fa0e000c0d2918a90c07b6035793` | `QA_PROMPT`, `QA_PROMPT_CAT_5`, `CONV_START_PROMPT`, the temporal suffix, the adversarial option format, the RAG context line format, reader call parameters (`num_tokens_request=32`, `temperature=0`) |
| `task_eval/evaluation.py` | `8e3be5d57ff2ff9ec5cd05939592f468c5f3f1fd95d13e431932bdf6bf0fd6fd` | `normalize_answer`, `f1_score` (Porter-stemmed), `f1` (comma-split multi-answer for category 1), the category-3 `;` rule, the category-5 phrase rule — re-implemented in `../locomo_scoring.py` and cross-checked against the clone on the box |
| `task_eval/evaluation_stats.py` | — | category order `[4, 1, 2, 3, 5]` in its report |
| `LICENSE.txt` | `41003d4a74749c0220e33dd415042164b5a1093ed401f36277234f772d22d3d0` | CC BY-NC 4.0 |

**The Mem0 paper's LLM judge** (arXiv 2504.19413, Appendix A; the metric the field's LoCoMo "J"
numbers cite) — https://github.com/mem0ai/mem0 at commit `aae5989e78a6188b3b047c104d960c9ad0927e75`
(the last commit that held `evaluation/`, 2025-07-08; retired to `mem0ai/memory-benchmarks` on
2026-06-13), **Apache License 2.0**, so copied verbatim into `mem0/`:

| file | upstream path | sha256 |
|---|---|---|
| `mem0/llm_judge.py` | `evaluation/metrics/llm_judge.py` | `ac2e242f6ea0b817ba1b229ff9e5271f6846b7b8a9aefa8a5a5a81ea58df3b3c` |
| `mem0/evals.py` | `evaluation/evals.py` | `26ceb5a177a7523a58e8894b9b73b0b8c034a258a3c67090b75db40068dbebc9` |
| `mem0/LICENSE` | `LICENSE` | `0bbcbe931c353293a2fafce08326181dfeea0e568c566afd4ce8337a70f5e219` |

`llm_judge.py` fixes `ACCURACY_PROMPT`, model `gpt-4o-mini` (an alias; this arm pins
`gpt-4o-mini-2024-07-18`, the only snapshot of that family), `temperature=0.0`,
`response_format=json_object`, and label `CORRECT` → 1. `evals.py` skips category 5 and passes the
gold answer and the prediction unprocessed as strings.

**Not used, recorded for the reader:** `mem0ai/memory-benchmarks` (Apache-2.0, commit `4b61c5d3…`,
`benchmarks/locomo/prompts.py`) is the 2026 platform protocol behind the vendor's current README
numbers: a different, rule-based judge (partial credit, 14-day date tolerance, paraphrase families)
with a `gpt-4o` default and a seven-step answerer prompt. A number under it is not comparable to a
number under the paper's judge, and this arm does not produce one.
