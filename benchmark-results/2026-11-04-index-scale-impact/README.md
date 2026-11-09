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

---

## Results (added after the run; nothing above was changed)

Run 2026-11-04 on the dev laptop (i7-9750H), `--max-workers=2`, from this branch's commit of
`IndexScaleReplay`. The tables are generated: `inventory.md` (rows and their `/config` snapshots)
and `summary.md` (everything else), both from `reproduce.sh`. A second replay from a freshly merged
cache wrote a byte-identical `raw/replay.jsonl`. Every number quoted below is in `summary.md` or
`summary.json`.

### Inventory

Every server result cited by a row from E86 on reports `index: VectorCollectionIndex`,
`semanticDedup=true@0.9`, `embedder: gemma`, `consolidation: false`, on a jar without #88:
**E104 (log), E110, E112, E113, E115, E117, E118**. Every result file under the 2026-09 campaign's
roots that carries a snapshot reports the same index and threshold; the campaign's log entries
(E90 to E109) do not name their files, so they stay `unknown` individually. E86, E87, E88, E89,
E111 and E119 are not server runs. E114 and E116 are built on E112's answers or compare against
E112, so they carry E112's status.

### What the bug did, by mechanism

- **Recall floor: no effect found.** On the 238 replayed questions not one query had a stored
  memory at raw cosine ≤ 0 within its top 200, so the semantic candidate set and the fused top-50
  were identical in both arms on every question. The bug's floor effect needs a scope with fewer
  positively-correlated memories than `k × overFetch`; with gemma on LongMemEval it did not occur.
- **Near-duplicate label: large, and harmful only through the id the store answered.** 2,778 of
  29,020 stored LongMemEval-S memories (9.57 %) and 157 of 1,426 oracle-split memories (11.01 %) were
  labelled near duplicates under the bug and admitted under the fix. All of them sit in
  [0.80, 0.90) and all were stored in both arms. Before #88 the server answered each of them with
  the neighbour's id, and the harness re-pointed that id at the later turn. The reader was then
  shown the later turn's round wherever the neighbour was retrieved: 600 of 5,950 replayed
  LongMemEval-S hits were read as the wrong turn under the bug, 79 under the fix (what remains is
  #64 itself: near duplicates at 0.90 and above, and exact duplicates). **Gold evidence in the reader's context changed on 19 of 119 replayed
  LongMemEval-S questions and 23 of 119 oracle-split questions**. Every change was a loss under the
  bug, and 3 and 3 of those questions lost every gold turn the fix shows them. All of it came from
  the label; none came from the floor.
- **Validation passed.** The replay predicts what the recorded runs logged. LongMemEval-S
  `stored_ids` mean absolute error is 2.58 for the bug arm against 17.63 for the fix arm, over 240
  question-replicate pairs (117 pairs with server store failures, #65, excluded). On the oracle
  split, the recorded hit-to-turn mapping (`hit_keys`) is reproduced exactly on 93 of 119 questions
  by the bug arm and on 49 by the fix arm. The proxy vectors (`"user: "` + content) and the
  sequential order therefore mirror the recorded runs closely, but not exactly.

### Decision (the rule as frozen)

From `summary.md`'s Decision table:

| row | B, measured part of the arm | sd compared | decision |
|---|---|---|---|
| E112 (LongMemEval-S judged) | 3.80 | 0.42 (E112's replicates) | **re-run** |
| E115 (oracle-split control, n = 1) | 4.60 | 0.42 (E112's, as frozen) | **re-run** |
| E113 (LoCoMo-10) | not replayed | — | **undetermined** |
| E104 (log), E110, E117, E118, the 2026-09 campaign (MemoryAgentBench) | not replayed | — | **undetermined** for the floor; the label has no path to the reader |

`B` counts only the replayed questions (119 of 500), so it is a lower bound on the affected count
and an upper bound on the move those questions alone could make. It already exceeds the sd. The
381 unreplayed LongMemEval questions are not estimated.

**What a re-run must change.** The harm came from #200 and #64 together. A re-run on a jar
carrying #88 (merged) and #209 removes both. Running with #88 alone would already remove the id
re-pointing, because a near-duplicate label then has no path to the reader. E114's comparison
against 68.07 and E116's re-judging of E112's answers inherit the re-run. The
`2026-11-02-g1-session-unit` record has no EVIDENCE row but also ran a pre-#88 jar
(`2a37d06`).

**LoCoMo.** Not replayed: no cache holds its turns. Its raw rows show the symptom: 1,773 to 1,778
of 1,986 contexts per replicate contain a dialogue turn mapped twice, the trace of a store answer
naming another turn's id. The rows cannot say which band or which duplicate kind caused it. Under
the frozen rule E113 is undetermined, not cleared. The symptom rate is far above anything the
LongMemEval replay saw, so this record suggests (outside the rule) re-running E113 on the same jar
as E112.

**MemoryAgentBench.** The reader reads hit text and the stored units are LLM-extracted facts that
are not on disk, so neither the label path nor the floor can be replayed. The label path does not
exist there (`run_memory_bench.py` never reads a store id; consolidation is off in every snapshot).
The floor path is not measured. The LongMemEval finding of zero affected queries is about turns,
not facts, and is not transferred.

## Regeneration (#303)

`reproduce.sh` has three steps with different requirements:

| step | writes | needs |
|---|---|---|
| `inventory.py` | `inventory.md`, `inventory.json` | the repository plus the recorded jars' commits and PR #88's (`549271be`), to answer whether each jar contains #88. Those commits predate the 2026-11-02/03 history rewrites and are reachable from no branch of the public repository; only clones made before the rewrites hold them |
| `summarize.py` | `summary.md`, `summary.json` | `longmemeval_s_cleaned.json` and `longmemeval_oracle.json`; `./fetch-data.sh` downloads both from the URLs in `memory-bench/harness/lme_protocol.json` to the paths read here and refuses a file whose SHA-256 differs from the pin |
| the replay (`indexScaleReplay`) | `raw/replay.jsonl` | the gemma-300m embedding caches under `$MEMORY_DATASETS/embeddings`, which are local and have no public copy |

`SKIP_REPLAY=1 ./reproduce.sh` re-derives every reported number from the committed
`raw/replay.jsonl`. `benchmark-results/regenerate_records.py --check` runs `summarize.py` in CI (the
datasets fetched and cached by their pinned digests). It runs `inventory.py` only where those commits
are present, and lists the replay as requiring external data. On 2026-11-09 both steps reproduced the
committed bytes in a clone that holds the pre-rewrite objects, `summarize.py` from freshly fetched
files.

**The `#88` column of `inventory.md` is not reproducible from the public repository.** CI's checkout
lacks the pre-rewrite commits, and there every row answers `unknown`.
`docs/history/2026-11-02-rewrite-map.tsv` cannot stand in. Mapping each commit to its successor and
asking the linearized history turns E117's and E118's `no` into `yes`: linearizing put #88 before
commits that were built without it. The committed `no` answers describe what the jars contained.
**Decision (owner, 2026-11-09): the pre-rewrite commits are not published under any ref.** The
history was rewritten on 2026-11-02 to remove text from commit messages that must not be public, and
republishing those commits would put it back. So the column stays reproducible only in a clone made
before the rewrite. `regenerate_records.py --check` runs `inventory.py` wherever those commits exist
and, everywhere else including CI, lists it as requiring external data with this reason
(`requires_commits` and `no_public_source` in `benchmark-results/regeneration.json`). Only the `#88` column depends on those commits, but
the script writes the whole inventory at once, so CI checks none of `inventory.md` or `inventory.json`.

`inventory.py` now lists rows E86 to E120. E120 is this record's own row, the last one when #210
ran. Rows added to EVIDENCE.md afterwards had made the inventory grow on every regeneration; they
are outside the question it answered. The committed inventory is unchanged.
