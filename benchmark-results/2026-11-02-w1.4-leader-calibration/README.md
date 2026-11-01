# W1.4 — One locally runnable leader, calibrated to its own number, then under our protocol

Status: protocol frozen before any run (this section is written before any number exists).

**Which leader, and why.** MemPalace raw (MIT, `MemPalace/mempalace` @ `e8098348`, 2026-08-31). Its
headline is **96.6 % R@5 on LongMemEval-S** — session-level retrieval recall with no LLM anywhere:
one document per session (the user turns joined), ChromaDB's default embedder (all-MiniLM-L6-v2),
nearest sessions by cosine distance. The per-question result file is committed upstream in
LongMemEval's own retrieval-log format, the script is deterministic, and it needs no API key, so
calibration is a clean reproduction rather than an estimate. The alternative, mem0 OSS, publishes its
open-source LongMemEval rows under GPT-5 as answerer and judge with a SageMaker-hosted embedder
(`mem0ai/memory-benchmarks` README, "OSS with different extraction models"), and its README's 94.4 is
the managed platform; neither can be reproduced here within a stated margin, and MemPalace's own
`BENCHMARKS.md` makes the same point about comparing retrieval recall with QA accuracy.

**Question.** (1) Does MemPalace raw reproduce its published 96.6 % R@5 on our copy of the dataset,
question for question? (2) With MemPalace's retrieval feeding **the same reader, the same reading
prompt, the same judge and the same floor** as E112, what judged accuracy does it reach, and how
does it compare with our deployable configuration under that one protocol?

**Hypothesis (believed, to be measured).** The retrieval reproduces exactly (the script is
deterministic and the embedder is a fixed ONNX model). Under the judge, session-level retrieval at
k=5 lands close to our turn-level k=50 (both hand the reader roughly a hundred turns), with the
difference on multi-session questions, where five whole sessions may miss evidence that fifty ranked
turns catch.

**Decision rule, written before the run.**
- Calibration row: MemPalace raw session R@5 on our run versus the committed file, overall and per
  question type; **passes if within 0.5 points overall** (the published figure is from a fixed script
  on a fixed file; anything larger is a deviation to explain, not a margin).
- Comparison row: judged accuracy (LongMemEval protocol, `gpt-4o-2024-08-06` judge, reader
  `gpt-4o-mini-2024-07-18`, n=3) for MemPalace raw at k=5 sessions and at k=10 sessions, beside E112
  (ours, k=50 turns) and the E112 floor (5.80). The two systems are compared only in this table, only
  under this protocol, and the retrieval unit and budget of each are printed beside the number.
- No MemPalace number is quoted anywhere before the calibration row exists (issue #9's third
  acceptance item).

**Kill criterion.** If the local reproduction differs from the committed file on more than 1 % of
questions' top-5 session sets, the calibration is recorded as failed with the per-question
differences and the comparison is not run.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| leader | MemPalace raw, session granularity, `benchmarks/longmemeval_bench.py` unchanged, run in its own `uv` environment | clone @ e8098348, `benchmarks/README.md` |
| calibration data | `longmemeval_s_cleaned.json`, sha256 `d6f21ea9…` (the same file as E112) | HF release |
| calibration metric | session `recall_any@5` as the script computes it, over all 500 questions (its per-question `metrics` block), compared with `benchmarks/results_mempal_raw_session_20260414_1629.jsonl` | upstream file |
| comparison arm | `run_longmemeval.py --retrieval-from <our reproduction jsonl> --retrieval-unit session --retrieve-num {5,10}`: whole sessions read in the benchmark's json history format, sorted by date, the "con" step-by-step prompt, 800 tokens, temperature 0; judge per type; abstention prompt for `_abs` | W1.2 harness, `run_generation.py` flat-session branch |
| reader / judge / floor | `gpt-4o-mini-2024-07-18` / `gpt-4o-2024-08-06` / the E112 floor (5.80, same reader, same no-retrieval prompt) | E112 |
| replicates | n=3 of the reader+judge stage per k; the retrieval stage is deterministic and run once (verified by the calibration itself) | W0.2 runner, `server: false` arms |

**Deviations from MemPalace's own setup** are recorded in `DEVIATIONS.md` as they are found.

## Log

- 2026-11-02T00:10Z the first attempt — `uv sync` in the MemPalace clone and its own
  `benchmarks/longmemeval_bench.py` — was refused by the operator's tooling policy ("code from
  external"). Recorded as D1 in `DEVIATIONS.md`; the calibration proceeds with our re-implementation
  of the same forty lines (`memory-bench/harness/mempalace_raw_retrieval.py`) against the same
  library (`chromadb` 1.5.9 inside the upstream's allowed range) and the committed per-question file.
