# #289 X2 — rerank only when first-stage retrieval is uncertain (evidence E130)

**Question.** The shipped reranker (MS MARCO MiniLM-L6) gained recall@5 on LongMemEval-S and lost
it on HotpotQA (#134 S3 and addendum A1). Can a gate that reranks only the queries whose
first-stage retrieval looks uncertain keep the gain, avoid the loss, and cut rerank calls by at
least half?

This is our extension, not a paper's method. *Routed Continual Learning* (arXiv 2610.38796) routes
tasks to memory mechanisms; it does not route a memory operation by query difficulty. Sources of
the protocol: integrallis/memory#289 (protocol, arms, decision rule and kill criterion, written
before any data), #361 (the umbrella), and `memory-research/research/arxiv-2610.38796-2026-11-08.md`
§4.2.

## Written before the run

### The recorded rankings are reusable (checked first, as the issue asks)

S3's per-query files under `benchmark-results/2026-11-04-local-rerank-s3/raw/` hold, for every
scored query and every configuration, the five returned ids best first, recall and reciprocal rank:
- never rerank (`off`): LongMemEval-S `raw/off/shard-{0,75,90}.tsv`, HotpotQA `raw/a1-hotpotqa/off.tsv`,
  with the `semantic-only`, `lexical-only` and `hybrid` rows;
- always rerank (`minilm-l6-rerank`): `raw/minilm-l6-rerank/shard-{0,75,90}.tsv` and
  `raw/a1-hotpotqa/minilm-l6-rerank.tsv`, one rerank call per query.

A gate is a function of first-stage signals only, and each query was scored in its own store. So a
gated arm's outcome for a query is the `off` row when the gate stays shut and the MiniLM-L6 row when
it opens. The gates and the oracle are re-scores with **zero reranker calls**.

What the recorded files do not hold: semantic similarity scores. Gm needs the top-1 and top-2
cosine, so the `off` arm is re-run on this build with one added output,
`-Dmemory.bench.semanticScores` (`DatasetSweep.writeSemanticScores`, this branch): each query's two
highest raw cosine similarities over its own documents, from the sweep's own exact index
(`BruteForceVectorIndex`, unit-normalised dot product), before the similarity floor, recency and
fusion. That run uses cached vectors only and loads no reranker.

**Do the recorded rankings come from the current default pipeline?** Checked at source, origin/main
`67386e2`:
- Embedder: EmbeddingGemma-300M Q8_0 (`gemma-300m`) is still the default; #184 (E121) found no
  replacement.
- Reranker: `StageModels` and `application.yml` still name
  `org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2`,
  the coordinate S3 ran. Library pins are unchanged since S3: vectors 0.1.32, models 0.5.12,
  modeljars 0.1.76.
- Retrieval settings: unchanged defaults (hybrid, RRF k=1, over-fetch ×4, recency 0.80, diversity
  off), `rerankOverFetch=3`.
- One rerank-path change landed after S3: #221 makes each retriever fetch
  `k × max(overFetch, rerankOverFetch)` when a reranker is present. With the defaults this is
  `max(4, 3) = 4`, the same as before, so the always-rerank arm's candidate pool is unchanged. This
  is a code reading; the always-rerank arm is **not** re-run (that would cost the model calls this
  design avoids).
- The never-rerank arm is re-run and must reproduce S3's rows byte for byte (the gate below). #184
  (2026-11-05) and C3/C5 (2026-11-08) already reproduced them; this run checks the current build.

### Data

- **LongMemEval-S** cleaned, questions 0–124, 119 scored (6 have no flagged answering turn). S3's
  three shards (offset 0 limit 75, 75 limit 15, 90 limit 35).
- **HotpotQA** (HippoRAG distribution), the first 200 questions in file order.

**Deviation from the issue, stated before the run.** The issue names LongMemEval-S (500). The
recorded rankings cover 119 queries; extending the always-rerank arm to 500 would need about 380
more haystacks embedded and about 1.3 h of reranker calls on this laptop. The issue's own
instruction is to re-score when the rankings are on disk, so this run uses the 119. A verdict that
turns on the LongMemEval-S interval is reported as limited by n=119, and a 500-query extension is
the follow-up in that case, not a reinterpretation of this run.

### Route

`:memory-bench:runDataset`, k=5, `retrievers fusion`, rerank `off`, `rerankOverFetch=3`,
gemma-300m from the #184 caches (copied to scratch and checked against these sha256 values before
use):
- HotpotQA: `ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a`
- LongMemEval-S (W0.1's two files merged, as S3 did): `6341ebe30d712cf2e97bd94015ea5bae9ed6621fef5fa204d3f210a6e6b90f72`

Only the `retrievers / hybrid` line decides anything.

### Arms (same k=5 output and same `rerankOverFetch=3` in every arm; no reader)

| arm | what it is | rows used |
|---|---|---|
| N | never rerank | this build's `off` re-run (= S3 `off`, by the gate) |
| A | always rerank, MiniLM-L6 | S3 `minilm-l6-rerank` |
| Gm | rerank when the semantic top-1 minus top-2 raw cosine margin is below a threshold | per query, A if open else N |
| Ga | rerank when the semantic and lexical top-5 sets overlap in fewer than *t* ids (0..5) | per query, A if open else N |
| Go | oracle: rerank exactly when A's recall@5 for that query exceeds N's | per query; the ceiling |

Ga's two top-5 sets are the `semantic-only` and `lexical-only` rows of the never-rerank arm, i.e.
each retriever alone under the default settings (recency applied), as the pipeline runs it.

### Threshold fit (never on the queries reported)

- **Split.** A query is in half `sha256(query id)[0] & 1` (0 or 1). Fixed before the run.
- **Fit on one half, report on the other, then swap.** Each query's gated outcome comes from the
  threshold fit on the half it is not in, and the reported numbers pool the two report halves.
- **Candidates.** Gm: every distinct margin in the calibration half, plus +∞ (always); rerank when
  `margin < t`, so the smallest candidate reranks nothing. Ga: `t` in 0..6; rerank when
  `overlap < t`.
- **Objective (decisive fit).** Among thresholds that rerank at most 50% of the calibration half,
  the highest calibration recall@5; ties go to higher MRR, then fewer reranks, then the smaller
  threshold. The cap is there because a gate that reranks more than half cannot meet the third
  shipping condition.
- **Secondary fit, recorded and not decisive:** the same objective without the 50% cap
  (`Gm-unconstrained`, `Ga-unconstrained`).

### Metrics

Recall@5 (primary, decides) and MRR (reported, decides nothing here), queries reranked, fraction
reranked, and rerank calls per 100 queries, per dataset.

**Wall time is not measured.** The issue asks for recall wall time p50/p95. No arm runs a reranker
in this design, so no recall is timed, and no wall time is derived from call counts. Calls are the
cost reported. A gate that ships is timed before it becomes an option.

### Statistics

Paired by query. Bootstrap over queries, 10,000 resamples, seed 20261109, percentile 95% interval of
the mean difference. Thresholds are held fixed inside the bootstrap, so the interval does not carry
threshold-fit variance.

### Decision rule (copied from #289; recall@5 decides)

The better fixed arm on a dataset is whichever of N and A has the higher recall@5 over all scored
queries (MRR breaks a tie). A gate ships as a recall option only if all three hold:
- **C1.** On both datasets it is not worse, outside the paired 95% bootstrap interval, than the
  better of N and A: the interval's upper bound for (gate − better fixed) is ≥ 0.
- **C2.** It beats A on HotpotQA or N on LongMemEval-S outside the interval: the lower bound for
  (gate − A) on HotpotQA, or for (gate − N) on LongMemEval-S, is > 0.
- **C3.** It cuts rerank calls by ≥ 50%: on each dataset it reranks at most half of the scored
  queries (A reranks all of them).

**Kill criterion (copied from #289).** If Go does not beat the better fixed arm outside the interval
(lower bound of Go − better fixed > 0) on both datasets, no gate can help. Then #289 closes, and the
reranker question is recorded as a model question (integrallis/models#355 role 4), not a routing
question.

### Gate, before any gated number is read

- Every recorded input's sha256 equals the values pinned in `summarize.py` (copied from the files on
  origin/main `67386e2`).
- This build's never-rerank per-query files are byte-identical to S3's (`off/shard-*.tsv`,
  `a1-hotpotqa/off.tsv`), and every run reports `0 to embed`.

If either fails, the run stops and the difference is reported; nothing is interpreted.

### What this cannot say

- Anything about LongMemEval-S beyond questions 0–124 (n=119; see the deviation above).
- Judged answer accuracy: no reader and no judge.
- Latency: no recall is timed.
- Truncation: A's LongMemEval-S rows were scored with about one candidate pair in eight cut to the
  512-token window (S3 A1). The gate inherits that; it is not separated out.
- Whether a gate fit here transfers to other data or another reranker.
- Already known before this run: the N and A means are S3's published numbers (LongMemEval-S A
  beats N, HotpotQA N beats A). What is new is every gated and oracle number.

### Machine

This laptop: Intel i7-9750H (6 cores / 12 threads, AVX2, no AVX-512), 32 GB, macOS 26.6.2, Temurin
25.0.3. vectors 0.1.32, models 0.5.12, modeljars 0.1.76.

### Run

- `SCRATCH=<dir> run-289.sh repro`: the never-rerank re-run with semantic scores, both datasets,
  writing `raw/<name>.log`, `raw/<name>.tsv`, `raw/<name>-scores.tsv` (OK / FAILED banner,
  `PIPESTATUS`).
- `run-289.sh score`: refuses until every repro log is OK, then `python3 summarize.py > results.md`.
  `summarize.py` applies the gate, the fit, the bootstrap and the rule; every number in the result
  comes from it.

## Control record

```text
Experiment:                    #289 X2, difficulty-gated rerank (retrieval only)
Provider / region / exact plan: none; local laptop (i7-9750H), no cloud box
Expected hourly and minimum charge: none
Maximum authorized spend:      0 (no box, no hosted call, no reranker call)
Correctness gate:              recorded inputs match pinned sha256; never-rerank rows byte-identical to S3
Performance gate:              none; no timing
Local evidence destination:    this directory (raw/, summarize.py output in results.md)
Secrets:                       none
```

## Log

- 2026-11-10 protocol, runner, summarizer and the `semanticScores` output committed and pushed
  (`c46d4ee2`) before any run.
- 03:17–03:19Z `run-289.sh repro`: HotpotQA and the three LongMemEval-S shards, all OK, every run
  `0 to embed`, no reranker loaded.
- `run-289.sh score`: the gate passed and `results.md` was generated.
- After reading the first `results.md`, a post-hoc table was added to `summarize.py`: one Ga
  threshold applied to both datasets, with no fit. It is labelled post-hoc in `results.md` and
  decides nothing; every number above it is unchanged. The machine-local home prefix in the four
  logs was rewritten to `~/` (#197), and the runner now does that itself. The per-query and score
  files were not edited.
- Rebased onto main after #356 (E129) merged. The protocol commit pushed before any data was
  `c46d4ee2`; after the rebase the same content is `0a5ac28d`. No record file changed in the rebase.

## Result (2026-11-10)

The tables are `results.md`, generated by `python3 summarize.py > results.md`. Everything below
restates it.

**Gate: passed.** Every recorded input matches its pinned hash. This build's never-rerank rows are
byte-identical to S3's on all four files, with 0 texts embedded. So for arm N the recorded rankings
are the current default pipeline's. Arm A is S3's recorded MiniLM-L6 rows, not re-run (see "Do the
recorded rankings come from the current default pipeline?").

**Kill criterion: not triggered.** The oracle gate beats the better fixed arm outside the interval
on both datasets:
- LongMemEval-S: Go 0.8284 against A 0.8057, +0.0227 [+0.0056, +0.0462], reranking 21 of 119.
- HotpotQA: Go 0.9375 against N 0.9125, +0.0250 [+0.0100, +0.0400], reranking 10 of 200.

**Gm (top-1 minus top-2 cosine margin): does not ship.** It fails C1 on LongMemEval-S: 0.7838,
worse than A by −0.0220 [−0.0431, −0.0022]. On HotpotQA it is within the interval of N (0.9100,
7 of 200 reranked).

**Ga (semantic/lexical top-5 agreement): passes all three conditions under the rule as written.**
- LongMemEval-S: 0.8034. Against A −0.0024 [−0.0238, +0.0224], so C1 holds. Against N +0.0290
  [+0.0084, +0.0515], so C2 holds. It reranks 56 of 119 (47.1%), so C3 holds. The threshold fit on
  each half was 2: rerank when fewer than 2 of the 5 ids agree.
- HotpotQA: the fit on each half was 0, so Ga reranks nothing and equals N at 0.9125. C1 holds
  trivially. C2 also holds here, because N beats A on HotpotQA (+0.0475 [+0.0150, +0.0800]).
- MRR, which decides nothing in this protocol: on LongMemEval-S Ga's MRR is 0.7731, against A
  −0.0251 [−0.0517, +0.0001].

**What the pass is, and is not.**
- The protocol fits a threshold per dataset, and the two fits differ: 2 on LongMemEval-S, 0
  (never) on HotpotQA. A recall option carries one threshold. The post-hoc table applies one
  threshold to both and decides nothing. At t=2, LongMemEval-S is as above, and HotpotQA reranks 4
  of 200 (2.0%) for 0.9050, −0.0075 [−0.0200, +0.0000] against N: inside the interval only at its
  edge. At t=3 HotpotQA falls to 0.8950 (−0.0175 [−0.0400, +0.0025]) with 20.5% reranked.
- On HotpotQA the held-out fit taught Ga to stay shut. The pass there is "never rerank" being the
  better fixed arm, not a gate that found the queries the reranker helps.
- LongMemEval-S is n=119, not the issue's 500 (deviation stated before the run).
- Latency is not measured. The protocol says a gate that ships is timed before it becomes an
  option.
- A's LongMemEval-S rows carry the 13% pair truncation measured in S3 A1.

**Verdict under the rule.** Kill not triggered. Gm fails. Ga meets the shipping rule on both
datasets as written: it keeps A's LongMemEval-S gain while reranking 47% of queries, and on
HotpotQA its fitted threshold never reranks. No product default or option changes in this record.
Three things stay open before Ga becomes a recall option, and this record settles none of them:
one threshold that holds on both datasets (the post-hoc t=2 sits at the edge on HotpotQA), the
LongMemEval-S 500 extension, and a timing run.

**Spend.** None: laptop only, no reranker call, no hosted call.
