# #184 section 4.1 — candidate default embedders, retrieval quality on two datasets

**Question.** On LongMemEval-S and HotpotQA, at k=5 with no rerank, which of the four qualified
Apache-2.0 ModelJars embedders meets the #184 default-tier and quality-tier quality targets, set
against the current default, EmbeddingGemma-300M Q8_0 (gemma-300m)? Do the model cards' prescribed
query and document prefixes help or hurt on this harness?

This run measures **quality only**. Latency, throughput and resident memory are the ModelJars#275
performance ledger on a dedicated box. Wall times in these logs come from a shared laptop and are
planning notes, not measurements.

## Written before the run

**Candidates.** Coordinates are read from the ModelJars catalog (`catalog/models.json`
`markerCoordinate`, and `catalog/embedding-qualifications.json` `qualified: true`). The copy read is
the working tree of the local ModelJars checkout, not a fetch of origin/main; see the control record.

| key (`-Dmemory.bench.model`) | marker | license | dim | pooling | native context |
|---|---|---|---:|---|---:|
| `granite-107m-q8` | `org.modeljars.huggingface:bartowski.granite-embedding-107m-multilingual-gguf.q8_0:1.0.0-q8_0.2` | Apache-2.0 | 384 | cls | 512 |
| `embeddinggemma2` | `org.modeljars.huggingface:ggml-org.embeddinggemma-2-gguf.q8_0:2.0.0-q8_0.1` | Apache-2.0 | 768 | mean | 262,144 |
| `qwen3-0.6b` | `org.modeljars.huggingface:qwen.qwen3-embedding-0.6b-gguf.q8_0:3.0.0-q8_0.2` | Apache-2.0 | 1024 | last-token | 32,768 |
| `minilm-l6-q5` | `org.modeljars.huggingface:second-state.all-minilm-l6-v2-embedding-gguf.q5_0:2.0.0-q5_0.2` | Apache-2.0 | 384 | mean | 512 |
| `gemma-300m` (the bar) | `org.modeljars.huggingface:ggml-org.embeddinggemma-300m-gguf.q8_0:3.0.0-q8_0.1` | LicenseRef-Gemma | 768 | mean | 2,048 |

The first, second and fourth were not wired into `DatasetSweep`. This change adds their markers as
`memory-bench` `runtimeOnly` dependencies and their keys to `MODELS`. The existing `granite-107m` and
`minilm-l6` keys are the Q4_K_M artifacts and are not used here.

**Prefixes.** Read from each model's own `config_sentence_transformers.json` `prompts` and model
card on Hugging Face on 2026-11-04:

| model | card prescribes | set (`-Dmemory.bench.prefixes`) | query prefix | document prefix |
|---|---|---|---|---|
| Granite-embedding 107M multilingual | none: the card shows no query or passage prefix, and `ibm-granite/granite-embedding-107m-multilingual` has no `config_sentence_transformers.json` (HTTP 404) | `none` | — | — |
| EmbeddingGemma 2 | yes: `google/embeddinggemma-2` `prompts.query` and `prompts.document` | `embeddinggemma2-retrieval` | `task: search result \| query: ` | `title: none \| text: ` |
| Qwen3-Embedding-0.6B | yes: `Qwen/Qwen3-Embedding-0.6B` `prompts.query`; `prompts.document` is empty | `qwen3-web-search` | `Instruct: Given a web search query, retrieve relevant passages that answer the query\nQuery:` (`\n` is a newline) | — |
| All-MiniLM-L6-v2 | none (`sentence-transformers/all-MiniLM-L6-v2` card) | `none` | — | — |

The two models with a prescribed prefix run twice, with `none` and with their set. gemma-300m runs
with `none`, as every earlier record did. The prefix reaches only the embedder's input. The store
and the lexical channel see the raw text, so the lexical line cannot move with a prefix set
(`DatasetSweepPrefixTest`). Each run prints its prefix set, escaped, on an `Embedding prefixes:`
line.

**Data.**
- LongMemEval-S cleaned (sha256 `d6f21ea9…` pinned in `DatasetSource`), questions 0–124, 119
  scored. S3's three shards: offset 0 limit 75, offset 75 limit 15, offset 90 limit 35.
- HotpotQA, HippoRAG distribution (sha256 `3ad9c0bc…` pinned), the first 200 questions in file
  order.
- Each query is scored against its own candidate documents in its own store, with brute-force exact
  search.

**Route.** `:memory-bench:runDataset`, k=5, rerank off, `retrievers fusion`. The decision line is
`hybrid` (RRF k=1, the default retrieval settings). Semantic-only and lexical-only are recorded
beside it.

**Gate, before any candidate is interpreted.** `run-184.sh` refuses a candidate stage until
`summarize.py --gate` passes.
1. **gemma-300m, HotpotQA 200, from cached vectors.** S3 A1's `off` cache is copied unmodified
   (sha256 recorded below). All of the following must hold:
   - every configuration line equals S3 A1's `raw/a1-hotpotqa/off.log` (hybrid 0.913 / 0.936);
   - every per-query row equals its `off.tsv`;
   - zero texts embedded.
2. **gemma-300m, LongMemEval-S, from cached vectors.** W0.1's `gemma-300m-box-a-final.vec` and
   `gemma-300m-shard-b2.vec` are verified against `SHA256SUMS` and merged with
   `mergeEmbeddingCaches`, as S3 did. All of the following must hold:
   - every shard's configuration lines and per-query rows equal S3's `raw/off`;
   - zero texts embedded;
   - the W0.1-method merge gives hybrid 0.774 / 0.771 and lexical-only 0.623 / 0.642.
3. **Lexical invariance, per candidate arm.** The lexical-only per-query rows (query, found,
   recall, reciprocal rank, returned ids) must be identical to gemma-300m's on the same dataset.
   This covers LongMemEval-S lexical 0.623 / 0.642 and HotpotQA lexical 0.813 / 0.883. Lexical
   retrieval never sees the embedder, so any difference is a harness defect. An arm that differs
   is not interpreted.

If gate 1 or 2 fails, the run stops and the difference is reported. Nothing below is run.

**Decision rule: the #184 tier targets, on the hybrid line.** A target is met when the exact mean
over the scored queries is at least the threshold.
- **Default tier:** LongMemEval-S recall@5 ≥ 0.757 and MRR ≥ 0.753, **and** HotpotQA recall@5
  ≥ 0.903 and MRR ≥ 0.926.
- **Quality tier:** LongMemEval-S recall@5 ≥ 0.792 **and** HotpotQA recall@5 ≥ 0.923.
- **Fast tier (reported):** LongMemEval-S recall@5 ≥ 0.674. HotpotQA is report-only for this tier.
- A tier whose dataset was not measured is reported as `not measured`, never as a pass or a fail.
- Quality is necessary, not sufficient. Latency, size, dimension and context (#184 sections 1 and 2)
  decide the rest, and this run does not measure them.
- A model with a prescribed prefix qualifies under whichever variant was measured. Both are
  reported, and neither is chosen after the fact without saying so.
- Prefix effect: a difference larger than two questions' worth (0.017 on LongMemEval-S, 0.010 on
  HotpotQA) is a finding. A smaller one is no effect at this n.

**Order and the 8-hour rule.** Every candidate arm runs HotpotQA first, because it has about 2,190
texts against LongMemEval-S's 54,845 distinct ones.
- The HotpotQA log gives an embedding rate: texts embedded per second of embedding wall time.
- If that rate projects LongMemEval-S (54,845 texts, two workers) at more than about 8 hours on this
  laptop, the LongMemEval-S arm is not run. The README says so, and the tiers needing it read
  `not measured`.
- LongMemEval-S turns are longer than HotpotQA paragraphs, so the projection is a lower bound.
- An LongMemEval-S arm still embedding after 8 hours of wall time is stopped. It is recorded as not
  completed, and its persisted vectors are kept for a later resume.
- Expected from the #184 incidental latencies: Granite and MiniLM run on both datasets. Qwen3-0.6B,
  and likely EmbeddingGemma 2, run on HotpotQA only. This expectation is not the rule.

**Kill criteria.** A model that fails to load or throws is reported as failed, with its exact error.
A log without its OK banner is not merged. The runner also refuses an OK banner when the sweep wrote
no per-query file, because `DatasetSweep` returns normally when the dataset or model is unavailable.

**What this cannot say.**
- Latency, throughput, memory: ModelJars#275.
- Judged answer accuracy: no reader and no judge.
- Whether a 512-token model's truncation costs recall. Each run prints how many texts were
  shortened to fit, and that count is reported, not separated out.
- Matryoshka truncation (#184 section 4.4) and record-length distribution (section 4.3).
- Anything beyond these two datasets' 119 + 200 questions. The noise bar is two questions' worth.

## Control record

```text
Experiment:                    #184 section 4.1, embedder quality (retrieval only, no rerank)
Provider / region / exact plan: none; local laptop, no cloud box
Expected hourly and minimum charge: none
Maximum authorized spend:      0 (no box, no hosted API call; weights from Hugging Face via ModelJars)
Correctness gate:              gates 1-3 above
Performance gate:              none; wall times are planning notes from a shared laptop
Local evidence destination:    this directory (raw/<model>/<prefixes>/, summarize.py -> results.md)
Secrets:                       none
```

- **Machine.** Intel i7-9750H (6 cores, 12 threads, AVX2, no AVX-512), 32 GB, macOS 26.6.2,
  Temurin 25.0.3. The machine is shared with other agents' builds; load average was 38 on 12
  threads when this protocol was written. Gradle runs with `--max-workers=2`, and the sweep uses
  two embedder instances. Every log records `hostname`, CPU brand and commit.
- **Libraries.** As pinned in `gradle.properties` on this branch: vectors 0.1.32, models 0.5.12,
  modeljars 0.1.76.
- **Catalog.** Read from the working tree of `projects/model-jars` on branch
  `release/flint-publication`, not origin/main. That checkout's `refs/remotes/origin/main` is
  `1b8e1fd`, the #184 pin. Remote main at reading time was `7a59e32`. A fetch of origin/main from
  this isolated session was not available. Every coordinate above resolves on Maven Central (Gradle
  resolution), and every model opens through `ModelJars.openEmbedding`.
- **Embedding caches.** These are outside the repository under
  `projects/memory-datasets/embeddings/q184-2026-11-05/<model>/<prefixes>/<dataset>/`, one per arm.
  They persist per batch, so a stopped run resumes. Logs redact that root as `<cache>` and the
  projects directory as `<projects>`.
- **Run.** `PROJECTS_DIR=<java-ai>/projects run-184.sh gate`, then `run-184.sh hotpotqa <model>
  <prefixes>` and `run-184.sh longmemeval <model> <prefixes>`.
- **Summary.** `python3 summarize.py > results.md` regenerates every table from `raw/`.

## Log

- 2026-11-04 before any run:
  - W0.1's three vector files checked against `SHA256SUMS` (all OK).
  - `gemma-300m-box-a-final.vec` and `gemma-300m-shard-b2.vec` merged into
    `gemma-300m/none/longmemeval/`: 55,698 records read, 54,845 written, 853 duplicates with
    identical vectors, no conflicts. These are S3's counts.
  - S3 A1's HotpotQA `off` cache copied unmodified into `gemma-300m/none/hotpotqa/`, sha256
    `ea12a1c4a1853f759a4c2aaf9bc23c51619d8aace187628b0af5bcd6155e9d2a` (source and copy).
  - A one-question HotpotQA load check of each candidate, into a throwaway cache, confirmed that
    all four markers resolve and open (384-, 384-, 768- and 1024-d). No number was taken from it.
  - `./gradlew build javadoc --max-workers=2` green on the harness change.

## Amendment, 2026-11-07, before any result was read

The first attempt was interrupted after committing this protocol. Its raw logs were lost with its
worktree and none of its numbers were recorded anywhere, so no result had been read. Its embedding
caches survive under `projects/memory-datasets/embeddings/q184-2026-11-05/`. Every arm below is run
again from the start against those caches, and every log prints its cache hits and misses
(`Embedding cache …: N of M distinct texts cached, K to embed`).

- **Rebased onto main `a956376`.** Since the protocol commit, main changed `MemoryStore` (+203
  lines) and other `memory-core` and `memory-api` code. Library pins are unchanged (vectors 0.1.32,
  models 0.5.12, modeljars 0.1.76). Gates 1 and 2 decide whether the rebase moved any retrieval
  result. Nothing is adjusted for it.
- **Index route.** `DatasetSweep.evaluate` builds each query's store on `new
  BruteForceVectorIndex(dimension)` (`memory-bench/.../DatasetSweep.java:498`), as W0.1 did. PR #215
  (#200) changed hit scoring in `memory-store-vectors` `VectorCollectionIndex` and the server's
  configuration. Neither is on this route.
- **Catalog.** Re-read from ModelJars origin/main `1066343` (2026-11-05) through the GitHub API, in
  place of the working-tree copy. All five `markerCoordinate`s and licenses are identical to the
  table above. All four candidates are `qualified: true` in `embedding-qualifications.json`.
- **`run-184.sh` data root.** When the checkout is a worktree, `$repo/..` is
  `.claude/worktrees/`. That directory holds a stray `memory-datasets/` with only a dataset
  download in it, so the old existence check accepted it. Runs would then have re-embedded
  everything into an empty cache and failed to find HotpotQA. The script now prefers
  `PROJECTS_DIR`, and it refuses to start unless both the reference repositories and the q184
  cache root exist. The gate logs record commit `881c5fa`, with this script change uncommitted. No
  harness code differs.
- **8-hour rule.** If a candidate's HotpotQA vectors all come from the cache, its log embeds
  nothing and gives no embedding rate. For such an arm, the projection uses the rate from that
  model's own HotpotQA texts embedded in this rerun, if any were embedded. Otherwise the LongMemEval-S
  arm is started. Its rate is read from the growth of its own persisted cache file, which grows by
  a fixed number of bytes per vector, over at least 30 minutes of embedding. If that rate projects
  the remaining texts past the 8-hour limit, the arm is stopped and its vectors are kept. The
  8-hour wall-time stop applies in every case. The decision and its evidence are logged below, per
  arm.

### Amendment, 2026-11-07, after gate 1 ran: a rounding defect in `summarize.py`, not in the run

`summarize.py --gate` first reported **FAILED**. Every check the protocol states passed:
- each configuration line equalled S3 A1 `off`;
- each per-query row equalled `off.tsv`;
- no text was embedded;
- all three LongMemEval-S shards matched exactly.

Two extra checks in the script did not match. They formatted the exact HotpotQA means in Python
and compared them with the log's strings. The hybrid recall mean is exactly 73/80 = 0.9125, and
the lexical-only mean is exactly 13/16 = 0.8125, in both this run and S3 A1. Java's `%.3f` rounds
half-up and prints `0.913` and `0.813`. Python's float formatting printed `0.912` and `0.812`.

The two checks now compare exact fractions against S3 A1's own `off.tsv`, and then the half-up
rounding against the log. They pass. The first output is kept as `raw/gate-first-run.out`. The
tier decision now also compares exact fractions with the thresholds, so float rounding cannot
decide a tier. No threshold, data or run changed.

The truncation column now reads `not counted (all from cache)` when a run embedded nothing. The
harness counts truncation only for the texts it embeds in that run, so a printed `0` for a cached
run was not a measurement. The 512-token models' truncation on LongMemEval-S is therefore **not
known** from this record.

## Run log, 2026-11-07/08 (UTC times from the logs)

Machine: the i7-9750H laptop above, shared, load average 18–90 during the runs.

- **Gates 1 and 2: passed.** Every configuration line and per-query row equals S3. Zero texts
  were embedded; cache hits were 2,185 of 2,185 on HotpotQA and 33,047, 7,156 and 16,698 of the
  same on the three LongMemEval-S shards. Gate 3 (lexical invariance) passed for every arm that
  completed.
- **granite-107m-q8 / none:** both datasets complete, all from cache (2,185 of 2,185; 33,047,
  7,156 and 16,698 of the same). Zero embedded.
- **minilm-l6-q5 / none:** both datasets complete, all from cache (the same counts). Zero embedded.
- **embeddinggemma2 / none and / embeddinggemma2-retrieval, HotpotQA:** complete, all from cache
  (2,185 of 2,185 each).
- **embeddinggemma2 / none, LongMemEval-S: stopped, not measured.** The HotpotQA vectors were all
  cached, so the run gave no rate, and the arm was started under the amendment: 0 of 33,047
  shard-0 texts cached. The harness's own progress line read `embedded 512/33047 (2%), 39 min
  elapsed, ~2479 min remaining`, which is 0.22 texts/s. That projects about 70 h for 54,845 texts,
  far past 8 h, so the arm was stopped at 07:03Z. Its log carries a STOPPED line and no OK banner.
  The cache keeps 512 vectors.
- **embeddinggemma2 / embeddinggemma2-retrieval, LongMemEval-S: not started.** It is the same
  model, and the prefix adds tokens to every input, so its per-text cost is not lower than the
  raw-text arm's. This is inferred, not measured.
- **qwen3-0.6b / none, HotpotQA:** complete, all from cache (2,185 of 2,185).
- **qwen3-0.6b / qwen3-web-search, HotpotQA: stopped incomplete, not measured.** 512 of 2,185
  were cached and 1,673 had to be embedded. The harness reported `embedded 512/1673 (31%), 85 min
  elapsed, ~194 min remaining`, which is 0.100 texts/s. The tool that launched the run killed it
  at its 2-hour background limit. No OK banner was written. The cache now holds 1,024 of 2,185
  vectors, so a resume embeds the remaining 1,161.
- **qwen3-0.6b, LongMemEval-S: not run** under the 8-hour rule. 0.100 texts/s on HotpotQA projects
  54,845 texts at about 152 h, and that is a lower bound.
- **What the gaps mean.** EmbeddingGemma 2 and Qwen3-0.6B have no LongMemEval-S number. Their
  default and quality tiers are `not measured` wherever LongMemEval-S is needed. Qwen3's quality
  tier is the exception: its HotpotQA miss (0.9100 < 0.923) already fails it. Measuring them needs
  the dedicated box of ModelJars#275, or a quiet machine. That is "not done yet", not "cannot be
  done".
- **`checkpointDir`.** The stray `.claude/worktrees/memory-datasets/cache/` comes from the Gradle
  property `memory.bench.checkpointDir`. Only `IndexRecallGate` reads it, and `DatasetSweep` does
  not. It played no part in these runs.

## Outcome

The tables are in [`results.md`](results.md), which `summarize.py` generates from `raw/`.
- **No measured candidate meets the default tier.** Granite-embedding 107M Q8_0 fails it on both
  datasets. It is 0.054 below the bar on LongMemEval-S hybrid recall@5 even though its
  semantic-only recall equals gemma-300m's. MiniLM Q5_0 fails it too.
- **MiniLM Q5_0 misses the fast tier** on LongMemEval-S, 0.6681 against 0.674. The 0.674 rung was
  the Q4_K_M artifact. This is one artifact against another on a single dataset, not a
  quantization finding.
- **EmbeddingGemma 2 is the only candidate above both HotpotQA thresholds**, with or without its
  card prefixes. Its LongMemEval-S arm was stopped under the 8-hour rule, so its tiers are not
  measured.
- **The EmbeddingGemma 2 card prefixes are within noise on HotpotQA.** The Qwen3 prefix variant is
  not measured.
