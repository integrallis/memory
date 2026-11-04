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

