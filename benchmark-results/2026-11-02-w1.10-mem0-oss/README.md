# W1.10 (#81) — mem0 OSS: reproduced on its own harness, then read under our protocol

Status: **stopped incomplete; no calibration and no comparison.** Stage 1 ingested 281 of 500
questions before the owner stopped all spend (2026-11-03T01:05Z). No accuracy from any stage is reported.
`regenerate.sh` from `raw/` once it exists; nothing is quoted before its stage has run.

**Which system, and why.** mem0's open-source pipeline (Apache-2.0), the configuration behind the
OSS LongMemEval rows in `mem0ai/memory-benchmarks` (README "OSS with Different Extraction Models";
`results/oss/longmemeval_gpt5.json`, 455/500 = 91.0 with gpt-5 extraction, gpt-5 answerer and
judge, top 200 memories). It is the second leader W1.4 could not calibrate, and the only one with a
committed per-question OSS artefact. The owner authorised running mem0's own code for this
(2026-11-02); the stack is built from pinned commits by `memory-bench/external/mem0/setup.sh`.

**Question.** (1) Does mem0 OSS, run by its own harness at the commits that produced the artefact,
reproduce 91.0 on LongMemEval-S? (2) With mem0's retrieved memories feeding **E112's reader,
reading prompt, judge and floor**, at a budget matched to ours, what judged accuracy does it reach,
and is it inside, above or below our 68.07 ± 0.42 under that one protocol? (3) The same on LoCoMo
against E113, where no OSS artefact exists to calibrate against.

**Hypothesis (believed, to be measured).** (1) reproduces within the tolerance below: the pins are
exact and the remaining deviations (D1–D3) are hosting, not method. (2) lands above E112 at the
matched budget, because extracted memories pack more evidence per token than raw turns, with the
largest gap on multi-session and knowledge-update; temporal-reasoning is the type at risk, because
mem0 OSS stamps memories with ingestion time (D3). The size is unknown.

## Decision rules, written before any stage runs

**Stage 0 — pilot (cost and pipeline check, not a result).** Their runner, `--per-type 1 --seed 42`
(6 questions, one per type), full configuration. Reports per-call tokens, latency and dollar cost
from the usage log, and the per-question wall time. No accuracy from it is quoted anywhere. The
full-run cost projected from it is written into this README before stage 1 launches.

**Stage 1 — calibration.** Their runner on all 500 questions at the pins, `--top-k 200
--top-k-cutoffs 200`, answerer and judge `gpt-5-2025-08-07`. Compared with
`results/oss/longmemeval_gpt5.json` by `mem0_calibration.py compare`:
- **reproduced if the overall accuracy is within 3.6 points of 91.0.** 3.6 = 1.96 × √2 × the
  binomial standard error of one 500-question run at p = 0.91: the band two independent runs of the
  same stochastic system (extraction, answerer and judge all at temperature 1) differ within 95 % of
  the time. Their number is one run, so no tighter claim is possible from either side.
- identical question ids required; per-type accuracy and per-question verdict agreement printed
  beside it, without a tolerance (types hold 30–133 questions).
- outside the band, the calibration is recorded as failed and the difference is attributed to a
  named cause from the deviations, or left unexplained and said so. Stage 2 still runs, and its
  rows are printed only with the calibration row beside them.

**Stage 2 — mem0's retrieval under our protocol (LongMemEval).** `run_longmemeval.py
--retrieval-from <stage 1 search results> --retrieval-unit memory`: the top-200 memories mem0
returned for each question, in its rank order, cut at k and read under E112's reader
(`gpt-4o-mini-2024-07-18`), the benchmark's reading prompt, E112's judge (`gpt-4o-2024-08-06`, per
type) and floor (5.80). Cutoffs 10, 20, 50, 200 from one retrieval (`--cutoffs`), mean reader
history tokens printed per cutoff.
- **the comparison row is the largest cutoff whose mean history is at most 25,502 tokens** (the
  budget E112 read); every other cutoff is printed as the budget curve.
- n=3 reader+judge replicates over the one ingestion. Ingestion is stochastic (gpt-5 extraction) and
  its variance is **not measured** here: one ingestion costs what stage 0 measures, and that limit is
  written beside the number.
- catch up / surpass as the plan defines them: overlap of 95 % t-intervals at ≤ budget is catch-up;
  mem0's lower bound above our upper bound is a lead for mem0; our lower bound above its upper bound
  is a lead for us. Per-type rows printed beside the overall.

**Stage 3 — LoCoMo.** Their LoCoMo runner, `--predict-only`, same pins and configuration, ingests
LoCoMo-10 and records mem0's search results; `run_locomo.py --retrieval-from ... --retrieval-unit
memory` reads them under E113's protocol (LoCoMo reading prompt, reader `gpt-4o-mini-2024-07-18`,
Mem0-paper judge on categories 1–4, LoCoMo F1), n=3. No mem0 OSS LoCoMo artefact exists, so this row
is labelled **uncalibrated**. Budget: E113 recorded none; its mean reader context at k=50 is
re-derived by script from its raw results before stage 3 is read, and the matched cutoff is chosen
by the stage-2 rule. If it cannot be re-derived, the row is count-matched (k=50) and labelled so.
The dataset (CC BY-NC) stays outside this repository; only scores and ids are committed.

**Kill criterion.** A stage whose usage log names a different model than pinned, whose mem0 or
memory-benchmarks commit differs from the pins, or whose question ids differ from the artefact, is
MISSING, not reported. Self-reported mem0 numbers (93.4, 94.4, 91.6, 92.5) are never set beside ours.

## Amendment A1 (2026-11-02, before stage 1 ran): the calibration target is the gpt-oss-120b artefact

Stage 0 measured gpt-5 extraction at $6.35 per question ($3,174 for 500); the owner's budget for this
work is under $100. mem0 committed three OSS runs with open extraction models, all with the same
embedder, store, answerer and judge. Stage 1 therefore reproduces
`results/oss/longmemeval_parasail_120b.json` (449/500 = **89.8**, extraction `gpt-oss-120b`) instead
of the gpt-5 file. Everything else in the stage-1 rule stands; the tolerance is the same formula at
the new artefact's own accuracy, **±3.75 points** (computed by `mem0_calibration.py compare`).
Extraction runs on OpenRouter pinned to one fp4 host (deviation D4); the stage-2 and stage-3 rules
are unchanged and read stage 1's retrieval. Gemma 4 31B (88.6) was the alternative; its hosted
price is about 7x gpt-oss-120b's for input on OpenRouter, over the budget.

## Protocol (frozen)

| element | value | source |
|---|---|---|
| harness | `mem0ai/memory-benchmarks` @ `edcd6f1d42400837b1fcb6997716f1769dc51a37` (the commit that committed `results/oss/`) | GitHub |
| mem0 | `mem0ai/mem0` @ `a6130c5436246a64c14c856fb254d462f4203700`, `feat/v3-pipeline` as of the run (PR #4805, merged 2026-04-14; the branch itself now 404s) | GitHub PR commits |
| configuration | gpt-5 extraction (temperature 0.1, dropped by mem0 for gpt-5), Qwen3-Embedding-0.6B via TEI truncated to 768 dims, Qdrant | `configs/sagemaker-azure.yaml`, deleted in `87e646e`, read at `87e646e^` |
| embedder | `Qwen/Qwen3-Embedding-0.6B` @ `c54f2e6e80b2d7b7de06f51cec4959f6b3e03418`, `text-embeddings-inference:cpu-1.9.3` | HF, TEI releases |
| vector store | `qdrant/qdrant:v1.17.1` (the release current at the run date) | Qdrant releases |
| Python deps | resolved with `uv --exclude-newer 2026-04-04T17:00:00Z` (the gpt-5 run's timestamp) | `setup.sh` |
| models | extraction, answerer, judge `gpt-5-2025-08-07` (stages 0–1); reader `gpt-4o-mini-2024-07-18`, judge `gpt-4o-2024-08-06` (stage 2) | artefact metadata, E112 |
| data | `longmemeval_s_cleaned.json`, sha256 `d6f21ea9…` (E112's file) | HF release |
| cost | every OpenAI response's usage recorded by `usage_hook/sitecustomize.py` | this repo |

**Deviations** are recorded in `DEVIATIONS.md` as they are found.

## Log

- 2026-11-02T16:27Z stack up on the laptop (Docker: Qdrant, TEI; mem0's server in its own venv). A
  one-turn smoke stored one memory and retrieved it with mem0's hybrid score breakdown; one
  extraction call cost 7,688 prompt and 950 completion tokens (896 reasoning), 13.8 s.
- 2026-11-02T16:28Z stage 0 started on the laptop and was stopped at 16:36Z after one completed add:
  TEI's CPU backend in Docker Desktop on this Intel Mac took 20–30 s of inference per batch with up to
  68 s queued (its log), so ingestion was embedding-bound, not LLM-bound; this Mac also cannot run a
  current PyTorch for a sentence-transformers fallback. Stage 0 moves to a Linux box. The eight
  extraction calls it made (usage log, kept as `usage-aborted-pilot.jsonl` outside the repo until
  the pilot's raw lands) averaged 7,987 prompt tokens (6,608 cached), 1,843 completion tokens (1,600
  reasoning), 16.9 s; eight calls are a pipeline check, not the cost measurement stage 0 is for.
- 2026-11-02T16:55Z harness smoke (synthetic memories, not mem0's): `--retrieval-unit memory` read
  end to end in `run_longmemeval.py` (unit, file sha and per-cutoff histories recorded) and
  `run_locomo.py` (rank-order `date: text` lines, mem0's `convN_qM` ids mapped by position).
- 2026-11-02 stage 0 on a ccx33 (Hetzner 174193386), 17:23Z to 20:22Z: mem0's runner, `--per-type 1
  --seed 42 --max-workers 6`, 6 questions. Embedding on the box's CPU was ~70 s per add; from 18:56Z
  TEI ran on a rented A100 (same image version and model revision; GPU and CPU vectors on 32 real
  turns: cosine 1.00000 on all, nearest neighbours 32/32). RunPod's proxy refused urllib's default
  agent until 19:00Z; 22 pairs failed ingestion in that window, so every pilot question is marked
  ingestion-failed by the runner and no accuracy from it is read. Cost, by `stage0_cost.py` from
  the usage log at `prices.json` (OpenAI's published gpt-5 rates):

  | caller | calls | cost | per question | x500 questions |
  |---|---|---|---|---|
  | mem0 extraction (gpt-5) | 1,453 | $38.09 | $6.35 | $3,174 |
  | their answerer + judge (gpt-5) | 12 | $0.18 | $0.03 | $15 |

  Mean extraction latency 26.6 s; completion tokens (mostly reasoning) are 88 % of the cost.

## Amendment A2 (2026-11-03): open models only, then no spend; the work stops here

At 00:57Z the owner ruled out hosted GPT calls ("no gpt calls only oss models"). mem0's runner was
answering and judging with gpt-5 as its artefacts did; it was stopped after 149 stage-1 calls and
resumed in mem0's own `--predict-only` mode (ingestion and search, no answerer, no judge), with the
OpenAI key replaced by an invalid placeholder. This removes the calibration itself: every committed
mem0 OSS artefact was answered and judged by gpt-5, so no open-model run can reproduce one. At
01:05Z the owner stopped all spend; the runner, server, embedder pod and both boxes were stopped and
deleted after their outputs were copied.

**State at stop.** 78,893 gpt-oss-120b extraction calls (pilot included), 281 of 500 questions with
mem0's top-200 search results written, 117 questions known to have lost pairs to server restarts
before D5, no question re-ingested. These search results are not used: the ingestion is incomplete
and partly damaged, and the stage-2 rule needs all 500.

**Spend, by `spend.py` from the committed usage logs:** OpenAI gpt-5 1,626 calls, $40.11 (of which
$38.09 is the stage-0 extraction pilot); OpenRouter gpt-oss-120b 78,893 calls billed $25.88. GPU
rental for the embedder (RunPod A100 for ~1.5 h at $1.39/h, A4500 for ~4.2 h at $0.19/h; times from
the pods' create and delete calls, not from a committed artefact) and two Hetzner boxes are not in
the logs.

**What this record does establish.** mem0's OSS pipeline at the published pins runs on this stack;
gpt-5 extraction costs $6.35 per LongMemEval-S question and gpt-oss-120b on fp4 hosts $0.06 per question in its pilot
($0.355 over 6 questions) and $0.000328 per call over all 78,893 calls (about $0.08 per question
at LongMemEval-S's 249 pairs per question); at the pin, mem0's
telemetry leaks one thread per event and its `add()` turns an extraction error into a silent empty
result (D5; the retry hook). The open question is unchanged: a mem0 LongMemEval number under one
protocol with ours.

