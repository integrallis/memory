# W1.4 — One locally runnable leader, calibrated to its own number, then under our protocol

Status: complete. Calibration exact; comparison arms k=5 and k=10 complete (n=3 each); box deleted.
Every number below is re-derived by `regenerate.sh` from `raw/` and from E112's committed summaries.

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
- 2026-11-02T00:38Z **calibration row.** `mempalace_raw_retrieval.py` over all 500 questions (ChromaDB
  1.5.9, default all-MiniLM-L6-v2 ONNX embedder, no API): session R@5 **0.9660** against the committed
  file's **0.9660**; **500 of 500 questions have the identical top-5 session set and the identical
  order**; R@1 0.806, R@3 0.926, R@10 0.982 also identical; per type identical (knowledge-update 1.000,
  multi-session 0.992, single-session-assistant 0.964, preference 0.967, user 0.914, temporal 0.947).
  Difference 0.00 points; kill criterion (>1 % of questions differing) not triggered. Our file (32 MB with the session texts, sha256 `55db0dac8b6f89c1…`) is kept outside the repository at
  `projects/memory-datasets/mempalace/mempalace_raw_session_ours_2026-11-02.jsonl`; `raw/mempalace_raw_session_ours.compact.jsonl`
  is the same 500 rows with the ranked session ids, timestamps and metrics only (what `--retrieval-from`
  and the comparator read). The upstream file is MIT and lives in the reference clone, sha256 `2b71b5e514279c28…`.

- 2026-11-02T04:11Z **k=10 arm complete**, 3 of 3 ok on the same cpx22 (≈ 35 min each, 0 failures, 0 retries,
  0 truncations): judged 71.20 / 71.20 / 69.20 → 70.53 ± 1.15, task-averaged 71.12;
  mean reader history 25,952 tokens, which is the budget E112 read (25,502). Server 174052580 and firewall
  11946868 deleted 04:11:58Z under the identity guard; inventory after: none.

## Result

One protocol for both systems: LongMemEval-S, the benchmark's reading prompt, reader
`gpt-4o-mini-2024-07-18`, judge `gpt-4o-2024-08-06`, the same floor. Each system's retrieval unit and
budget is printed beside its number; nothing else differs. Tables as `regenerate.sh` prints them.

| arm | retrieval unit, budget | n | judged accuracy | task-avg | margin over floor |
|---|---|---|---|---|---|
| ours, E112 (hybrid, gemma-300m, no extraction) | 50 turns → rounds | 3 | 68.07 ± 0.42 | 68.61 | +62.27 |
| MemPalace raw (MiniLM sessions) | 5 sessions | 3 | 71.60 ± 0.80 | 73.51 | +65.80 |
| MemPalace raw (MiniLM sessions) | 10 sessions | 3 | 70.53 ± 1.15 | 71.12 | +64.73 |
| floor (reader alone) | — | 1 | 5.80 | 6.71 | — |

Replicates and 95 % t-intervals (df=2): MemPalace k=5 72.40 / 70.80 / 71.60, [69.61, 73.59]; MemPalace k=10 71.20 / 71.20 / 69.20,
[67.66, 73.40]; ours (E112) [67.04, 69.10]. Reader budget, mean history tokens over the 500 questions: k=5 **13,568**,
k=10 **25,952**, ours **25,502** — k=10 is the budget-matched row, k=5 reads about half our context.

| type | ours k=50 turns | MemPalace k=5 | MemPalace k=10 | floor |
|---|---|---|---|---|
| knowledge-update | 76.9 | 80.8 | 84.6 | 2.6 |
| multi-session | 52.6 | 60.1 | 54.6 | 5.3 |
| single-session-assistant | 84.5 | 94.6 | 96.4 | 23.2 |
| single-session-preference | 38.9 | 53.3 | 32.2 | 3.3 |
| single-session-user | 94.8 | 89.5 | 96.7 | 2.9 |
| temporal-reasoning | 63.9 | 62.7 | 62.2 | 3.0 |
| abstention | 73.3 | 76.7 | 76.7 | 10.0 |

**Reading, as measured.** Under one protocol the leader's retrieval beats ours at half the context
(k=5: +3.5, its interval clear of ours) and at matched context (k=10: +2.5, where the
intervals overlap at n=3, so the matched-budget lead is suggested, not established). Doubling the
session budget did not move MemPalace raw outside its own interval (71.60 → 70.53): five
sessions already carry what the reader needs, and five more add text, not evidence. The task-averaged
number falls further (73.51 → 71.12) because the preference slice, 30 questions, swung from
53.3 to 32.2 — six answers — which says the slices under 100 questions are not stable at n=3 and
must not be read as effects on their own. Where the gap sits is the same at both budgets: whole
sessions carry the assistant's side and the conversational surroundings, which is what assistant-side
(+10.1 / +11.9) and knowledge-update (+3.9 / +7.7) questions need; multi-session is +7.5 at k=5 and
+2.0 at k=10; single-session-user is ours at k=5 (−5.3) and theirs at k=10 (+1.9); temporal-reasoning
is even. The embedder is not the explanation in the direction one would guess: MemPalace's is a
22M-parameter MiniLM against our 300M gemma. The retrieval unit is. This is the result the
hypothesis predicted in direction and understated in size, and it is published as the null it is for
"our deployable retrieval is competitive on LongMemEval at this unit": it is not, at either budget.
It is the measured gap that #67 (the session-unit arm) targets, and the catch-up plan's LongMemEval
surpass criterion is set from this table: a lower bound above 73.59 at ≤ 13,568 tokens.

**What it does not say.** Nothing about MemPalace's product beyond this retrieval; nothing about
its published 96.6 % R@5 beyond that it reproduces exactly; nothing about extraction, consolidation
or adjudication (neither arm runs them here). It is a one-benchmark, one-reader comparison at n=3:
the half-context lead is established, the matched-context lead is not (overlapping intervals), and
the per-type slices are indicative only.

**Regenerated 2026-11-09 (#303).** `summarize_replicates.py` gained per-replicate fields after
these summaries were written (`dataset_revision` in #77, `split` in #78, `judge_protocol`,
`judge_deviation` and `judge_configured` in #318), so the committed `summary*.json` no longer matched
what `regenerate.sh` writes. They were regenerated and every number in them is unchanged: the only
differences are the added fields. `split` and `dataset_revision` are `null` because this record's
results files predate them and carry neither; they name the dataset by file and SHA-256 instead
(`dataset.file`, `dataset.sha256`). `judge_protocol` is `null` because the runs predate #318, and
`judge_deviation` is `false` for that reason, not because a pin was checked. The CI check
`benchmark-results/regenerate_records.py --check` now fails if this record stops regenerating to its
committed bytes.
