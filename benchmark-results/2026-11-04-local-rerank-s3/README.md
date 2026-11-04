# #134 S3 — local rerankers against no rerank, retrieval only

**Question.** Does either of the ModelJars catalog's two qualified local rerankers, placed after
hybrid fusion, retrieve better than no rerank at the same budget? If one does, it becomes the
default reranker; if neither does, rerank stays off and a stronger small reranker goes to S4.

## Written before the run

**Data and route.** W0.1's cell, unchanged (`benchmark-results/2026-10-31-w0.1-embedder-requal`):
LongMemEval-S cleaned, questions 0–124 (119 scored; 6 have no flagged answering turn), each query
scored against its own candidate documents in its own store, brute-force exact search, EmbeddingGemma
300m Q8 (`org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1`, 768-d),
default retrieval settings (hybrid, RRF k=1, retrieval over-fetch ×4, recency 0.80, diversity off),
k=5. Retrieval recall@5 and MRR; no reader, no judge.

**Vectors.** W0.1's cached vectors, not re-embedded: `gemma-300m-box-a-final.vec` (questions 0–74
and 90–124) and `gemma-300m-shard-b2.vec` (75–89) under
`projects/memory-datasets/embeddings/w0.1-2026-11-01/`, verified against their `SHA256SUMS` before
use and left untouched. `MergeEmbeddingCaches` (tested in `EmbeddingCacheTest`) merges them into a
scratch directory under the name the sweep looks for (`8abc2805873cd76c6771768874f08411.vec`, the
digest of model id, dimension and format version). Merge output: 55,698 records read, 54,845
written, 853 duplicates with identical vectors, no conflicts. Every run prints its cache hits and
misses before embedding; a miss is embedded fresh (correct, slow) and reported.

**Arms** (one arm per run, selected by `-Dmemory.bench.rerank`):

| arm | `memory.bench.rerank` | resolved reranker |
|---|---|---|
| no rerank (baseline) | `off` | none |
| identity (control) | `identity` | the widened pool in retrieval order, no model |
| MS MARCO MiniLM-L6 | `minilm-l6-rerank` | `org.modeljars.huggingface:cstr.ms-marco-minilm-l-6-v2-gguf.q4_k_imatrix_g7c_f7:2.0.0-q4_k_imatrix_g7c_f7.2` |
| mxbai-rerank-xsmall | `mxbai-rerank-xsmall` | `org.modeljars.huggingface:mixedbread-ai.mxbai-rerank-xsmall-v1.f16:1.0.0-f16.1` |

The two markers are the two `qualified: true` entries of ModelJars `catalog/reranking-qualifications.json`
(origin/main `1b8e1fd`), coordinates read from `catalog/models.json` `markerCoordinate`, both present
on Maven Central (HTTP 200 on the POMs, 2026-11-03).

**Rerank mechanics.** The production path: `MemoryStore`'s six-argument constructor with the
reranker and `rerankOverFetch=3` (the facade's and the server's default), so hybrid fusion keeps
k × 3 = 15 candidates, the cross-encoder (`LocalReranker`, memory-inference) orders them, and the top
5 are scored. Budget-matched: every arm scores exactly k=5. The identity control isolates what the
widened pool alone does: hydration re-sorts the 15 fused candidates by recency-adjusted score before
the stage sees them, so "15 then keep 5 in that order" is not guaranteed to equal the baseline's 5.

**Observability.** Each run prints the resolved reranker coordinate, the over-fetch, and the rerank
calls per configuration; a rerank arm with zero calls on any configuration throws and the run fails.
Calls are expected to equal the query count (every query has hundreds of candidates). Per-query
outcomes (`-Dmemory.bench.perQuery`) are written for every configuration, so shards merge exactly
rather than from rounded per-shard means.

**Groups run.** Baseline: `retrievers fusion`, exactly W0.1's command. Rerank arms and the control:
`retrievers` (semantic-only, lexical-only and hybrid, each with the stage). Only the hybrid line
decides anything; the other two are recorded, not interpreted.

**Shards.** W0.1's partition: offset 0 limit 75, offset 75 limit 15, offset 90 limit 35 (69 + 15 + 35
= 119 scored queries), merged by query count.

**Pass gate (before any rerank number is trusted).** The baseline must reproduce W0.1 exactly:
every configuration line of every shard identical to W0.1's shard logs (`raw/shard-a-cpx62/shard-a.log`,
`raw/shard-b2-ccx33/shard-b2.log`, `raw/shard-a2-cpx62/shard-a2.log`), and the merged table hybrid
0.774 / 0.771 and lexical-only 0.623 / 0.642. If it does not, the run stops and the difference is
reported; no rerank arm is interpreted.

**Decision rule (#134 S3).** On the hybrid line, merged over 119 queries:
- One question is 0.0084 of recall@5; W0.1 treats a difference of more than two questions
  (> 0.017) as a finding.
- A reranker *beats* no rerank only if its recall@5 exceeds the baseline's by more than 0.017 and
  its MRR is not lower than the baseline's by more than 0.017.
- If both beat it, the one with the higher recall@5 becomes the default (MRR breaks a tie).
- If neither does, rerank stays off by default, the result is published as a null, and
  Qwen3-Reranker-0.6B (Apache-2.0) is proposed for ModelJars intake (S4).
- Recall@5 is primary because the budget is fixed at k=5: what the reader gets is the set. MRR is
  reported beside it and can veto, not promote.

**Kill criteria.** A reranker that fails to load, or throws on any query, is reported as failed
with its exact error, not dropped. A run whose log lacks its OK banner is not merged.

**What this cannot say.**
- Judged answer accuracy: no reader, no judge (that is W1.2's protocol and needs a hosted reader).
- Anything beyond one dataset. A positive here is followed by the same comparison on a second
  dataset (`runDataset` on HotpotQA or 2WikiMultihopQA) before the default flips; a null here is a
  null for LongMemEval-S retrieval, not for reranking in general.
- Latency. Rerank wall time is recorded from laptop runs for planning only.
- Whether a cross-encoder's 512-token window truncates long turns: if the model truncates silently,
  the effect is inside the measured number and is not separated out.

**Machine.** This laptop: Intel i7-9750H (6 cores / 12 threads, AVX2, no AVX-512), 32 GB, macOS
26.6.2, Temurin 25.0.3. Shared with other builds; Gradle runs with `--max-workers=2`. Libraries as
pinned on this branch: vectors 0.1.32, models 0.5.12, modeljars 0.1.76 (W0.1 ran models 0.5.9 /
modeljars 0.1.73; the reproduction gate covers that difference, since the vectors are reused).

**Run.** `run-s3.sh <arm>` runs the three shards for one arm through `memory-bench/vps/runarm.sh`
semantics (OK / FAILED banner, `PIPESTATUS`), writing `raw/<arm>/shard-<offset>.log` and
`raw/<arm>/shard-<offset>.tsv`. `summarize.py` derives every number in the result from those files.

## Control record

```text
Experiment:                    #134 S3, local rerankers against no rerank (retrieval only)
Provider / region / exact plan: none; local laptop (i7-9750H), no cloud box
Expected hourly and minimum charge: none
Maximum authorized spend:      0 (no box, no hosted API call)
Correctness gate:              baseline reproduces W0.1 per shard and merged (above)
Performance gate:              none; rerank wall time recorded for planning only (laptop time)
Local evidence destination:    this directory (raw/<arm>/, summarize.py output in results.md)
Secrets:                       none
```

## Log

- 2026-11-04T03:47Z protocol and harness committed (`911685d`) before any run; W0.1 vector files
  verified against `SHA256SUMS` (all three OK) and merged into a scratch cache (counts above).
- 03:52–03:54Z baseline (`off`) and identity control, three shards each, all OK; every shard
  reported 0 texts to embed.
- 03:54–05:07Z MiniLM-L6 arm, three shards OK. 05:07–05:36Z mxbai-rerank-xsmall arm, three shards
  OK. No run failed, no rerank configuration reported zero calls, and no cache miss occurred.

## Result (2026-11-04)

The tables are `results.md`, generated by `python3 summarize.py > results.md` from `raw/<arm>/`
(logs with OK banners, per-query TSVs). Nothing below is typed from memory; it restates
`results.md`.

**Gate: passed.** Every configuration line of every baseline shard is identical to W0.1's shard
logs (21 of 21 lines), and the W0.1-method merge gives hybrid 0.774 / 0.771 and lexical-only
0.623 / 0.642. The exact per-query mean of the hybrid MRR is 0.7703; W0.1's 0.771 is the merge of
three rounded shard means, as its README already explains.

**Decision under the rule.**
- MS MARCO MiniLM-L6 beats no rerank. Its hybrid recall@5 gain is more than the 0.017 bar, and its
  MRR rises too. 21 questions improve on recall, 6 get worse, 92 are unchanged.
- mxbai-rerank-xsmall gains more recall@5 but loses MRR by more than 0.017, so the MRR veto
  written before the run rules it out. It ranks the right turn into the five more often but
  lower within them.
- The identity control differs from the baseline by one question's recall and no MRR. So the
  widened pool alone explains none of the gain; the cross-encoder's ordering does.
- Under the protocol, MiniLM-L6 is the **candidate** default. It becomes the default only after
  the same comparison on a second dataset, which has not been run.

**Not settled by S3.**
- **A second dataset.** Required by the protocol before the default flips; not yet run.
- **Latency.** Laptop wall time inside the reranker (planning only, shared machine, not a
  benchmark): MiniLM-L6 Q4_K spent 4,330 s on 5,355 candidates, about 0.8 s per candidate or about
  12 s per 15-candidate recall. mxbai F16 spent 1,672 s, about 0.3 s per candidate. At that rate
  the MiniLM Q4_K path is too slow for a per-recall default on this hardware. It is also slower
  than the 70M-parameter F16 model, which suggests the quantized BERT kernel path, not model size,
  is the cost. A bench-box timing run and a models issue are the next step, before any default
  flips.
- **Truncation.** Neither model reported truncating a long turn; whether truncation happens
  silently inside the reranking runtime was not separated out.
- **Judged accuracy.** This is retrieval only, no reader and no judge.
- Semantic-only and lexical-only lines with the stage are in `results.md`, recorded and not
  interpreted.

**Spend.** None: laptop only, no box, no hosted call.

**Redaction.** The scratch-cache path in the committed logs is shown as `<scratch>` (a
machine-local temporary directory); nothing else in `raw/` was edited, and `summarize.py`
regenerates `results.md` identically from the redacted logs.

## Addendum A1 — second dataset and truncation (written 2026-11-04, before either ran)

The protocol above requires a second dataset before MiniLM-L6 can become the default. This
addendum fixes that comparison, and a truncation count, before any of it runs.

**No gemma-300m baseline exists on a second dataset.** The September embedder ladder
(`2026-09-02-embedder-ladder`) ran LongMemEval-S only. The only HotpotQA and 2WikiMultihopQA
records are `2026-09-01-retrieval-ablation-vps`: 1,000 questions each, with the all-MiniLM-L6-v2
Q4_K_M **embedder** (384-d), not gemma.

**Dataset: HotpotQA** (HippoRAG distribution, sha256 `3ad9c0bc…` pinned in `DatasetSource`).
Chosen over 2WikiMultihopQA because hybrid retrieval wins outright there in September, so the
pipeline under test is the one that earns its place on this data. Each question carries about ten
candidate paragraphs, two of them supporting. The rerank pool of 15 therefore holds every
candidate, so the stage reorders the whole candidate set.

**H0, harness gate (no rerank, MiniLM embedder).**
- Run: `-Dmemory.bench.model=minilm-l6`, `limit=1000`, `retrievers fusion`, fresh embeddings in a
  scratch cache.
- These must be identical to September's printed lines (`results-raw.txt`): semantic-only 0.838 /
  0.883, lexical-only 0.826 / 0.879, rrfK=1 0.887 / 0.914, rrfK=10 0.886 / 0.906, rrfK=60
  0.880 / 0.904, rrfK=200 0.880 / 0.904.
- Today's `hybrid` line runs the current default, rrfK=1, so it must equal 0.887 / 0.914.
- **Lexical-only exact is a hard gate.** It does not touch the embedder, so it pins the dataset,
  loader, BM25 and scoring. If it differs, nothing below is run or interpreted.
- A difference only on the embedder-dependent lines is reported as a finding about the embedding
  path. It does not stop the decision arms, which all use one build and one embedder.

**Decision arms (gemma-300m, the production embedder).**
- HotpotQA, the first 200 questions in file order (`limit=200`), k=5, fresh gemma-300m
  embeddings in a scratch cache.
- Arms: `off` (`retrievers fusion`), and `identity`, `minilm-l6-rerank` and `mxbai-rerank-xsmall`
  (`retrievers`). Same mechanics as S3: overFetch 3, top 5 scored.
- Cross-check: the `off` arm's lexical-only per-query rows must equal H0's for the same 200
  questions, since lexical retrieval is embedder-invariant.

**Decision rule (the same rule, at n=200).**
- One question is 1/200 of recall@5 at most; two questions' worth is 0.010.
- A reranker beats no rerank only if hybrid recall@5 rises by more than 0.010 and MRR falls by no
  more than 0.010.
- **MiniLM-L6 becomes the default only if it passes on both LongMemEval-S and HotpotQA.** If it
  fails here, rerank stays off and S4 (Qwen3-Reranker-0.6B intake) is proposed.
- Independently of quality, the default also waits on models#360, the rerank speed issue.
- mxbai runs because it is cheap. It already failed the MRR veto on LongMemEval-S, so it cannot
  become the default from this addendum.

**Truncation (working agreement section 3: handle the limit and report its rate).**
- Read at source: both rerankers truncate silently, longest side first, to the window. The window
  is the GGUF context length for MiniLM-L6 (`GgufRerankingModel.score` → `GgufTokenizer.encodePair`)
  and `max_position_embeddings` for mxbai (`DebertaV2Engine.score` → `DebertaV2Tokenizer.encodePair`),
  in models v0.5.12. `ModelJars.openReranker` (modeljars v0.1.76) passes the model through
  unchanged.
- To count it, re-run the identity arm with `-Dmemory.bench.rerankPairs` on LongMemEval-S (S3's
  three shards) and on the HotpotQA subset. This records exactly the pairs every reranker was
  handed, since the pool is fixed before the stage runs.
- `RerankWindowProbe` encodes each pair with each model's own tokenizer, unbounded, and counts
  those over the window: per configuration, the pairs, the queries touched, and the longest pair.
- The pair files are scratch (large, regenerable). The probe logs are committed.

**Run and record.**
- `run-a1.sh <h0|arms|window>` runs the stages. `arms` refuses to start until H0's log carries
  its OK banner.
- Raw output goes under `raw/a1-hotpotqa/` and `raw/a1-window/`.
- `summarize_a1.py` generates `results-a1.md` from them.

### A1 log

- 2026-11-04 addendum, tools and runner committed (`6a4fa5b`) before any A1 run.
- 05:43–06:50Z H0: 10,811 MiniLM texts embedded fresh, OK.
- 06:50Z first `arms` attempt. The runner was stopped by the operator session's two-hour
  background limit while the `off` arm was embedding (1,536 of 2,185 gemma vectors persisted). Its
  log had no OK banner and was overwritten by the restart; no result was taken from it.
- 07:4xZ restart: the `off` arm reused the 1,536 cached vectors and embedded 649. OK 07:59Z.
  identity OK 07:59Z, MiniLM-L6 OK 09:09Z, mxbai OK 09:27Z.
- 09:27–09:29Z window stage: identity re-runs with pair recording, then both probes, all OK.
- The pair-recording re-runs produced per-query TSVs byte-identical to the identity arms
  (`raw/identity/shard-*.tsv` against `raw/a1-window/longmemeval-identity-*.tsv`, and the HotpotQA
  pair). So the recorded pairs are exactly the pools the rerankers were handed.
- The laptop was heavily shared during the run (load averages up to 136), so any wall time in
  these logs is not a measurement.

### A1 result

The tables are `results-a1.md`, generated by `python3 summarize_a1.py > results-a1.md` from
`raw/a1-hotpotqa/` and `raw/a1-window/`.

**H0: hard gate passed, with drift on the embedder lines.**
- Lexical-only reproduces September exactly, which pins the dataset, loader, BM25 and scoring.
- The embedder-dependent lines differ from September by at most 0.003 recall@5 and 0.001 MRR over
  1,000 questions. The embedder truncated the same 18 texts.
- The September MiniLM HotpotQA vectors no longer exist: the box was deleted, and the local
  MiniLM cache holds MuSiQue texts only, with 0 shared keys. So the drift cannot be attributed
  from vectors. **It is reported, not explained.**
- Unlike the gemma Q8 path (byte-identical in W0.1), the MiniLM Q4_K embedding path may have moved
  between models 0.3.x and 0.5.12. That is believed, not tested.
- Per the addendum, this does not stop the decision arms. They all ran on one build with one
  embedder, and the `off` arm's lexical-only rows equal H0's for all 200 questions.

**Decision arms (gemma-300m, HotpotQA first 200).**
- Neither reranker beats no rerank, and both lose recall@5.
  - MiniLM-L6: 10 questions better, 27 worse, recall@5 −0.0475, MRR +0.0090.
  - mxbai: 16 better, 26 worse, recall@5 −0.0275, MRR −0.0089.
- Every query's pool held all of its candidates (1,990 pairs over 200 queries, about 10 each).
  So the reranker alone decides the top 5, which is why its three configuration lines are
  identical.
- The identity control equals no rerank exactly.

**Decision across both datasets.**
- MiniLM-L6 passes on LongMemEval-S and fails on HotpotQA. Under the rule written before either
  run, **rerank stays off by default**, and S4 (Qwen3-Reranker-0.6B intake to ModelJars) is
  proposed.
- This is a null for "a qualified local cross-encoder as the default reranker". It is not a null
  for reranking in general.
- Why HotpotQA goes the other way is a hypothesis, not tested here: a pointwise cross-encoder
  scores each paragraph against the question alone. The second-hop (bridge) paragraph often
  shares little text with the question, so it can be pushed below distractors the first-stage
  hybrid had kept. LongMemEval's evidence is a single turn that answers the question directly.

**Truncation (working agreement section 3).**
- Both runtimes truncate an over-long pair silently, longest side first, to a 512-token window.
- Measured on the exact pairs scored:
  - LongMemEval-S hybrid: 13.3% of pairs for MiniLM-L6 (237 of 1,785; 99 of 119 queries
    touched; the longest pair is 8,755 tokens) and 12.7% for mxbai (226 of 1,785).
  - HotpotQA: 0.2% (4 of 1,990) and 0.1% (2 of 1,990).
- So S3's LongMemEval-S gain was measured with about one candidate in eight cut to the window.
  Whether the gain is larger or smaller without truncation is not separated out here.
- HotpotQA, where both rerankers lose, is essentially untruncated. Truncation does not explain the
  HotpotQA loss.

**Spend.** None: laptop only.
