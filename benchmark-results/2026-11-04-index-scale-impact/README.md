# #210: what the #200 score-scale bug did to results measured on the `vectors` route

Protocol written and committed before any number below was computed. The results section is added
after the run and does not change anything above it.

## Question

PR #209 found that `VectorCollectionIndex.search` (memory-store-vectors) passed the vectors engine's
COSINE score through unchanged. That score is `(1 + cos) / 2`
(`vectors-core/.../SimilarityFunction.java:77-93`, read in the local vectors checkout), while every
threshold above the index SPI is on the raw-cosine scale. Two thresholds were therefore shifted on
the server's default `vectors` route, which has been the default since E89 (2026-09-08):

1. **Recall floor.** `MemoryStore.semanticCandidates` keeps `score > similarityFloor`, default 0.0.
   On the bug's scale this keeps every memory with raw cosine above −1, so memories with raw cosine
   ≤ 0 entered the semantic candidate list.
2. **Near-duplicate admission.** `score >= nearDuplicateSimilarity`, default 0.90
   (`AdmissionSettings.java:72`, applied at `MemoryStore.java:856-858`). On the bug's scale this
   is raw cosine ≥ 0.80.

Which recorded results did this reach, through which mechanism, and could it have moved a headline
number beyond that number's own recorded noise?

## What admission does with a near duplicate (read at source before writing this protocol)

This decides what "affected" can mean, so it is stated first.

- **Order.** Exact-hash dedup first, then structural contradiction, then semantic dedup
  (`MemoryStore.decide`, `MemoryStore.java:694-874`). The exact hash covers the segment, the type,
  the content and the metadata except the write authority (`MemoryRecord.contentHash`,
  `memory-api/.../MemoryRecord.java:172-196`).
- **Comparison set.** `index.search(embedding, 5, MemoryFilter.any().inScope(segment))`: the five
  highest-scoring records in the candidate's segment, of any type and any validity. The first
  neighbour scoring below the threshold stops the scan; the first one at or above it whose type
  matches the candidate's makes the decision `NearDuplicate`.
- **A near duplicate is written.** Both branches call `write(candidate, embedding)` before returning
  (`MemoryStore.java:865-867` today; the same at lines 527-529 of `6380a53`, the W1.2 jar's commit,
  and since `5710452` of 2026-09-02). The record is stored under its own id and indexed. **The bug
  did not drop memories.** It changed the decision's label and everything downstream that reads
  the label.
- **What reads the label.**
  - The REST store response. Before PR #88 (merged 2026-11-02 14:57 UTC, `549271b`), the server
    answered a `NearDuplicate` with the *neighbour's* record and id (`MemoryApiController.java:231-234`
    at `6380a53`; issue #64). None of the jars behind the rows inventoried here contains `549271b`
    (checked with `git merge-base --is-ancestor`).
  - The LongMemEval and LoCoMo harnesses map each retrieved hit to a dataset turn by the id the
    store answered first, and by `(sessionId, text)` only when the id is unknown
    (`run_longmemeval.py` `history_string`, `run_locomo.py` `context_of`). Their `id_map` is
    written in completion order, so when a later turn is answered with an earlier turn's id, that
    id is re-pointed at the later turn. Whenever the earlier record is retrieved, the reader is
    shown the later turn's round instead. That is the only path found from the label to a reader.
  - The consolidation tier is offered only `Admitted` records (`MemoryApiController.java:275`).
    Every inventoried run reports `consolidation=false`, so this path is inert here (the inventory
    checks it).
  - MemoryAgentBench (`run_memory_bench.py`) reads hit text, never a store response id, so the
    label has no path to its reader.

## Inventory method (`inventory.py`, generated table)

- Rows: every EVIDENCE.md row from E86 onward, both the table rows and the dated log entries (E88
  to E109).
- A row's raw sources: the `benchmark-results/<dir>` paths its text cites, plus
  `memory-bench/harness/results/**` and `benchmark-results/2026-09-sota-campaign/raw/**` result files
  whose `run_tag` the row's text names verbatim.
- The `/config` snapshot of each result: `config-before.json` beside it, or else the
  `server_config` / `server_config_before` / `server_config_after` block inside the result file.
  From it: `index`, `admission` (semantic dedup on/off and threshold), `embedder`, `facts`,
  `consolidation`, `retrieval`. From the result's own config: dataset and ingest unit. From
  `deployed.txt`: the jar's commit, and whether it contains `549271b` (#88).
- A row with no result file carrying a snapshot is **unknown**, never inferred. A row that is a
  code finding or an in-process measurement with no server run says so.

## Replay method (`IndexScaleReplay`, memory-bench, Java)

The real `MemoryStore` admission and hybrid recall, run twice per question on the same input:

- **fix arm**: `BruteForceVectorIndex`, raw cosine (what #209 makes the `vectors` route return).
- **bug arm**: the same index behind a wrapper that returns `(1f + score) / 2f` for every hit, the
  map `SimilarityFunction.COSINE` applies. Everything else is identical.

Both arms run the server's defaults, asserted against the recorded `/config` strings:
`AdmissionSettings.defaults()` must describe as the recorded `admission`, and the retrieval
settings must describe as the recorded `retrieval` (`hybrid floor=0.00 overFetch=4 rrfK=1
recency=w=0.80 diversity=off`). A mismatch stops the tool. Lexical channel: `Bm25TextIndex`, as
the embedded and bench stores use.

What is replayed, per dataset:

- **LongMemEval-S** (E112) and **the LongMemEval oracle split** (E115), with the harness's ingest:
  user turns only, stripped, non-empty, one memory each, one fresh segment per question, metadata
  as `MemoryApiController.createMemory` builds it from the harness payload (`authority`, `trust`,
  `topics`, `sessionId`), `occurredAt` = session date with seconds = turn index. Admission order is
  the harness's submission order (session, then turn). The recorded runs used 2 to 4 concurrent
  store workers, so their real order differed locally. The validation below measures how much that
  matters.
- **Vectors.** gemma-300m q8_0 (the server's `GEMMA` coordinate, cache file
  `8abc2805…`/`70b5280c…` named by `EmbeddingCache.fileFor`). No cache holds the bare stripped turn
  text the harness stored. The available cache holds the same turns as `"<role>: <content>"`
  (`LongMemEvalEvalSet.java:135`). **Those vectors are used as a proxy** for the stored text, and
  the proxy is validated against the recorded runs before any count is used (below). Questions are
  embedded verbatim in the cache, which is what the server embedded for the query. A question
  whose turns are not all in the cache is **not replayed** and counted.
- Per question, per arm: every admission decision; for each turn its best same-segment similarity
  at admission and the neighbour's id; the ids the pre-#88 server would have answered (own id,
  existing id for an exact duplicate, neighbour's id for a near duplicate); the harness's `id_map`
  and `text_map` built from those answers in submission order; the top-k recall (k = 50,
  `touch=false`, `now` = a fixed instant identical in both arms); each hit mapped to a turn exactly
  as the harness maps it; the set of gold turns (`has_answer`) in the mapped context.

**Validation (decides whether the proxy replay is used).** The recorded runs carry, per question,
`stored_ids` (distinct ids the store answered) and `mapped_by_text`. The replay predicts both for
each arm. The replay is used only if its bug-arm prediction of `stored_ids` matches the recorded
replicates better than its fix-arm prediction does (lower mean absolute error over the replayed
questions). Both errors are reported. Otherwise the replay is reported as failing validation and
no count from it is used.

**Not replayed** (stated, never estimated): LoCoMo-10 (E113), because no cache holds its turns; the
MemoryAgentBench rows (E110, E117, E118 and the 2026-09 campaign), because their stored units are
facts an LLM extracted at run time and are not on disk. For these, only what the raw artifacts
record directly is reported. For LoCoMo that is the share of contexts in which the harness mapped
two hits to the same dialogue turn, the observable symptom of an id collision.

## Candidate impact

From the same replay: a query's semantic candidate set changed if the fix arm's semantic list
(`score > 0`, at most `k × overFetch` = 200) differs from the bug arm's. Equivalently, fewer than
`min(200, segment size)` stored memories have raw cosine > 0 with the query. Reported per dataset:
queries whose candidate set changed, queries whose fused top-k changed, and queries whose gold
turns in the mapped context changed through this channel alone (dedup labels held equal).

## What counts as affected

- A **memory** is *reclassified* if it is `NearDuplicate` in the bug arm and `Admitted` in the fix
  arm: best raw cosine to a same-type record already in its segment in [0.80, 0.90). It is stored
  in both arms.
- A **question** is *affected* if the set of gold turns in its mapped reading context differs
  between the arms, through either channel: id re-pointing (dedup labels) or the candidate floor.
  Also reported: questions whose mapped context differs at all, gold or not.
- A **row** is *affected* if its `/config` reports `index=VectorCollectionIndex` with semantic dedup
  on. All rows found are on a pre-#209 jar, because #209 is not merged.

## Decision rule

For each replayed arm, with *q* = affected questions (gold-in-context changed, either direction) and
*n* = questions in the arm, the largest move the bug could have made in the headline is
`B = 100 × q / n` points (every affected question flipping its label the same way).

- `B` greater than the row's recorded replicate sd: **list the arm for re-run** in the budgeted
  campaign. E112 uses its own sd over n = 3. E115 is an n = 1 control under E112's protocol and
  records no sd of its own, so it is compared with E112's sd, which its README quotes beside it.
- Otherwise: **record the null**, with `B`, the sd it was compared with, and the mechanism counts
  that explain why it is small.
- A row that was not replayed is **undetermined**. It is neither cleared nor listed, and the
  observed symptom count is reported beside it.

Kill criteria: a dataset digest mismatch; a settings `describe()` mismatch with the recorded
`/config`; a validation failure (then no replay count is used).

## Run

Local CPU only, no network, no hosted model: `./gradlew :memory-bench:indexScaleReplay
--max-workers=2`, then `python3 summarize.py`. `reproduce.sh` re-runs both and re-derives every
number in the results section from `raw/`.
