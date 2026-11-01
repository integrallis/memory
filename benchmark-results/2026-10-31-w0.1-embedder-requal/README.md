# W0.1 — re-qualify the embedder parity claim (E8) on the current libraries

Issue: integrallis/memory#4. Branch `w0.1-embedder-parity` (from `chore/deps-2026-10-31`).

**Question.** E8 (2026-09-02) measured in-process `embeddinggemma-300m` Q8 with hybrid retrieval at
recall@5 0.774 / MRR 0.770 on LongMemEval-S questions 0–124 (119 scored), level with the API
ceiling's best configuration (`text-embedding-3-large` hybrid 0.775 / 0.768), with semantic-only at
0.744 / 0.715 and lexical-only (embedder-invariant) at 0.623 / 0.642. Those gemma vectors were
produced on models 0.3.31 / vectors 0.1.20. Both libraries have since pinned reduction order and
replaced the vector `EXP` activation on x86 ("output values on x86-64 do change"). Does the cell
reproduce on vectors 0.1.32 / models 0.5.9 / modeljars 0.1.73?

**Pass condition, written before the run.** Semantic-only and hybrid recall@5 and MRR each within the
cell's own run-to-run noise of the September values — and this cell is deterministic given the
vectors (E7), so "noise" here is the per-question discreteness of 119 questions: one question is
0.0084 of recall. A difference of more than two questions on any metric (> 0.017) is a finding to
explain, not a pass. Lexical-only must reproduce exactly (0.623 / 0.642): it does not touch the
embedder and is the built-in sanity check that the dataset, chunking and scoring are unchanged.

**Protocol (identical to E8 except the libraries).** `./gradlew :memory-bench:runDataset` with
`-Dmemory.bench.dataset=longmemeval-s -Dmemory.bench.model=gemma -Dmemory.bench.k=5` and the subset
by `offset`/`limit`, `--args="retrievers fusion"`; each query scored against its own candidate
documents in its own store, brute-force exact search; **fresh embedding cache** (the September
vectors must not be reused, since the point is to re-embed under the new numerics). Sharded by
question offset across two boxes and merged by question count, as the September run was.

**Second measurement, cheap and direct.** The September gemma vectors are cached locally
(`memory-datasets/embeddings`, keyed by text digest and model). After the run, compare new against
old vector for the same texts: fraction bit-identical, cosine distribution. That quantifies the
numerics change itself rather than only its effect on recall.

## Preflight control record

```text
Experiment:                    W0.1 embedder re-qualification (issue #4)
Provider / region / exact plan: Hetzner Cloud, fsn1: one cpx62 (16 shared vCPU, 32 GB, EUR 0.2452/h)
                               and one ccx33 (8 dedicated cores, 32 GB, EUR 0.2612/h) — the account's
                               core limits allow exactly these two; image ubuntu-24.04 x86 (161547269);
                               ssh key vectors-bench-v2 (114663461); firewall TCP/22 from the operator /32
Expected hourly and minimum charge: EUR 0.51/h combined; hourly billing
Maximum authorized spend:      EUR 4.00 (September's gemma rung cost EUR 1.1 on 4 × cpx51)
UTC creation deadline:         2026-11-01T01:30Z (record written at 01:02Z; the first create attempt at 01:03Z failed on a shell word-splitting slip, retried)
UTC deletion deadline:         2026-11-01T08:00Z (label delete-by on both boxes)
Correctness gate:              lexical-only reproduces 0.623 / 0.642 exactly on the merged subset;
                               the embedder marker resolves to ggml-org.embeddinggemma-300m-gguf.q8_0
                               and its weights' SHA-256 is recorded; the model's own dimension (768) is
                               reported by the run
Performance gate:              none; texts/second recorded for planning only
Local evidence destination:    this directory (raw/<shard>/ run output; this README)
Secrets on the boxes:          none (no API arm; the oracle numbers are the September record)
```

## Log

- 2026-11-01T01:04:35Z boxes created (see list); firewall memory-w01-ssh id 11940007.
  173876873   memory-w01-a   cpx62   2.31.107.212
  173876882   memory-w01-b   ccx33   2.31.139.96
- 2026-11-01T01:10:07Z shards launched: shard-a on memory-w01-a (cpx62, 16 vCPU) offset 0 limit 75, embedWorkers 5, gguf threads 3; shard-b on memory-w01-b (ccx33, 8 cores) offset 75 limit 50, embedWorkers 2, gguf threads 3. Dataset fetched by DatasetSource from the pinned HF URL with its recorded SHA-256; embedding cache empty on both boxes (fresh vectors).
- 01:11Z both shards embedding (shard-a 69 queries, shard-b 50 queries = the 119 E8 scored; gemma-300m 768-d resolved from Central). **Old-vector provenance for the second measurement:** the September ladder's gemma vectors were computed on the fleet boxes and deleted with them; only the shard result text was kept. The local 768-d cache `memory-datasets/embeddings/8abc2805873cd76c6771768874f08411.vec` (19,594 vectors, written 2026-09-08 by the E89 index-recall gate on the same pins, models 0.3.31 / vectors 0.1.20, LongMemEval-S from question 0) overlaps the subset by text digest and is the old side of the comparison; the overlap size is reported by `compare-vectors.py`, not assumed.
- 02:25Z progress: shard-a 12,800 / 33,047 texts in 74 min (2.9 texts/s, five workers on 16 shared vCPU; finish ~04:25Z); shard-b 3,072 / 23,583 in 70 min (0.73 texts/s, two workers on 8 dedicated cores; finish ~10:15Z, past the deletion deadline). **Re-plan, scoring unchanged:** shard-b killed (its `runarm` log carries the FAILED banner for that run, by design) and restarted as **shard-b2 = offset 75 limit 15**, reusing the 3,072 vectors already in its cache; **shard-a2 = offset 90 limit 35** queued on box a to start the moment shard-a reports OK. Three shards (0–74, 75–89, 90–124) merge by query count exactly as two would: each query is scored against its own candidate documents in its own store, so the partition is arbitrary. Per-worker throughput: 0.58 texts/s on the shared box against 0.37 on the dedicated one — noted, not explained.
- 02:26Z shard-b2 (offset 75, limit 15, two workers) started on box b; the killed shard-b run left 3,072 cached vectors it reuses. The box-b cache file name `8abc2805873cd76c6771768874f08411.vec` equals the local September file name — the name is the digest of model id, dimension and format version, so this confirms the local 768-d cache is gemma-300m, the right old side for the vector comparison.
- 2026-11-01T04:05:09Z shard-b2 OK (15 queries at offset 75; 7,245 texts, 3,072 reused; 2h incl. the reuse): semantic-only 0.446 / 0.622, lexical-only 0.190 / 0.249, hybrid 0.374 / 0.611 (recall@5 / MRR). Log, the killed shard-b log and the fresh vector cache copied to raw/shard-b2-ccx33/. Box memory-w01-b (173876882) deleted, GET 404. Vector comparison against the September cache in raw/shard-b2-ccx33/compare-vs-september.txt.
- 04:08Z **vector comparison, shard-b2 against the September cache:** 416 texts shared (the September file holds LongMemEval-S from question 0; shard-b2 starts at question 75, so the overlap is the texts the two ranges have in common), **416 of 416 bit-identical**, cosine 1.0 at every percentile, max per-component difference 0.0, all norms 1.0. The September vectors were produced on 2026-09-08 under models 0.3.31 / vectors 0.1.20 on this workstation (i9-14900HX, AVX2); the new ones under models 0.5.9 / vectors 0.1.32 on an AMD EPYC box. For this embedding path the "numerics changed" note does not bite: identical vectors across two library versions and two machines, consistent with E7. Shard-a's cache (questions 0–74) overlaps the September file far more and is the definitive check.
- 2026-11-01T04:23:53Z shard-a OK (69 queries at offset 0 — the 6 skipped questions all fall in 0–74, as in September; 34,596 texts in 11,374 s = 3.04 texts/s, five workers on 16 shared vCPU): semantic-only 0.864 / 0.742, lexical-only 0.853 / 0.794, hybrid 0.953 / 0.836 (recall@5 / MRR). Log and a snapshot of the fresh vector cache in raw/shard-a-cpx62/. shard-a2 (offset 90, limit 35) started automatically on the same box at 04:21Z.
- 04:27Z **vector comparison, shard-a against the September cache: 19,490 shared texts, 19,490 bit-identical** (cosine 1.0, max per-component difference 0.0, all norms 1.0). That is essentially the whole September file (19,594 vectors; the 104 unmatched keys are texts outside questions 0–74). Result in raw/shard-a-cpx62/compare-vs-september.txt. Conclusion for this path: gemma-300m Q8 embeddings through modeljars are byte-identical across models 0.3.31→0.5.9, vectors 0.1.20→0.1.32 and two machines (AVX2 workstation in September, AMD EPYC box today). The recall and MRR numbers must therefore reproduce exactly unless the retrieval code moved between the campaign build and `main`; the lexical-only line and the merged table decide that.

- 05:52Z shard-a2 OK (35 queries at offset 90; 17,121 texts in 5,415 s, 33,047 reused from the box's cache): semantic-only 0.634 / 0.701, lexical-only 0.355 / 0.512, hybrid 0.593 / 0.710. Log, follow-up driver log and the box's final vector cache (all 50,168 fresh vectors) in raw/shard-a2-cpx62/.
- 2026-11-01T05:54:00Z box memory-w01-a (173876873) deleted; firewall memory-w01-ssh (11940007) deleted; inventory re-audited (servers, firewalls, volumes, primary IPs, floating IPs, snapshots all zero). Box time: cpx62 ~4.8 h, ccx33 ~3.0 h; about EUR 2.0, under the EUR 4 ceiling.

## Result

Merged by query count over the three shards (`merge-shards.py`, output in `merged.txt`), 119 queries,
k=5, identical question set to E8:

| configuration | September (E8) recall@5 / MRR | 2026-11-01 recall@5 / MRR | difference |
|---|---|---|---|
| semantic-only (gemma-300m) | 0.744 / 0.715 | **0.744 / 0.715** | 0 / 0 |
| lexical-only (BM25, embedder-invariant) | 0.623 / 0.642 | **0.623 / 0.642** | 0 / 0 |
| hybrid, rrfK=1 | 0.774 / 0.770 | **0.774 / 0.771** | 0 / +0.001 |
| hybrid, rrfK=60 (MRR) | 0.642 | 0.641 | −0.001 |
| API ceiling, 3-large hybrid (recorded, not re-run) | 0.775 / 0.768 | — | — |

**Gate: passed.** Every line is within rounding of September: the two 0.001 differences are what
merging per-shard values rounded to three decimals produces under two different shard partitions
(September used four shards at 32/31/25/31 queries, today three at 69/15/35); one question moves
recall by 0.0084 and MRR by at least 0.0017, so no question changed outcome. Lexical-only is exact,
which pins the dataset slice, chunking, BM25 and scoring as unchanged between the campaign build and
`main`.

**Why it reproduces exactly.** The fresh gemma vectors are byte-identical to September's for every
shared text (19,490 of 19,490 and 416 of 416, `raw/*/compare-vs-september.txt`), across models
0.3.31 → 0.5.9, vectors 0.1.20 → 0.1.32, and two machines. Given identical vectors the retrieval
pipeline is deterministic, so the table had to reproduce unless retrieval code had moved; it did not.

**What this licenses.** E8's parity claim — in-process gemma-300m hybrid level with the API ceiling's
best configuration on identical questions — stands on the current libraries; the "numerics changed"
caveat recorded in the CHANGELOG does not apply to the gemma embedding path through modeljars (it
may still apply to other kernels; nothing here tests them). The claim remains what it was: k=5 on
LongMemEval-S questions 0–124, retrieval recall and MRR, not judged answer accuracy, and the API side
is September's recorded vectors, not a re-run.

**Cost of the re-qualification.** 7.8 box-hours, no API spend. Throughput: 3.0 texts/s with five
workers on 16 shared vCPU, 0.73 texts/s with two workers on 8 dedicated cores — the dedicated box is
slower per worker on this workload, unexplained and recorded.

**Vector caches.** The fresh `.vec` files (263 MB, regenerable) are kept outside the repository per the
working agreement, at `projects/memory-datasets/embeddings/w0.1-2026-11-01/`; their hashes:

  442141cebf38d3cc7a3f424b7e0e028b742209a6e79bbac69025d6095efa45e9  gemma-300m-box-a-final.vec
  a04e4d8861d197dd8f4f7308ea464acc42d47a9253aa99045c9f14d4583b8844  gemma-300m-shard-a-snapshot.vec
  7cf6fe4ef297a8bd1787b448760afaf08e46229b394f67269a232bb75734b3b5  gemma-300m-shard-b2.vec

The comparison outputs (`raw/*/compare-vs-september.txt`) and the merged table are the committed record.
