# #339: vector generations and bytes per memory operation

Evidence id E129. The protocol below (cells, metrics, arms, decision rule, kill criterion) was
committed and pushed before any of its data existed. The result section is added after the runs and
changes nothing above it.

## Background (read at source, vectors-db 0.1.32 and memory `origin/main` 529bfb23)

- `MemoryStore.commitIndexes()` (`memory-core/.../MemoryStore.java:3987`) commits the vector index
  and the text index. It is called once at the end of every write path (`remember` :1026, `admit`
  :1097, `invalidate` :2027, `supersede` :2116, `verify` :3719, and the rest), and once at the end of
  every recall that returns at least one record (`hydrateAndTouch` :3323-3325), after `touch`
  rewrites each returned record.
- `touch` (:3993) calls `writeWithExistingEmbedding` (:3998), which calls
  `VectorIndex.upsertRecord` (:4001). On the vectors route that is
  `VectorCollectionIndex.upsertRecord` (`memory-store-vectors/.../VectorCollectionIndex.java:422`):
  it stages a delete and an append of a `Document` with the same id, the same vector, the same text
  and `MemoryFilters.metadataOf(record)`.
- A touch changes only `lastAccessedAt` and `accessCount` (`MemoryRecord.withAccess`,
  `memory-api/.../MemoryRecord.java:202`). `MemoryFilters.metadataOf`
  (`memory-store-vectors/.../MemoryFilters.java:120`) writes neither. The document a touch stages is
  therefore identical to the one already stored, but it is still staged work.
- vectors' `commit()` returns without writing when nothing is staged
  (`VectorCollectionImpl.commitUnderLock`, `vectors-db/.../VectorCollectionImpl.java:1101-1104`).
  With staged work, a persistent collection writes a new `gen-NNNN/` directory
  (`commitPersistent`, :1226-1474). For the default `IndexType.FLAT`
  (`VectorCollectionBuilder.java:123`) the append-only path is not taken (`canAppendHnswGraph`,
  :1991-1993, is HNSW-only), so `vectors.bin`, `metadata.bin` (which carries every document's text)
  and `idmap.bin` are written in full, tombstoned rows included.
- Old generation directories are deleted only by vectors' background-compaction daemon, which runs
  only when the builder is given `backgroundCompaction(Duration)` (`VectorCollectionBuilder.java:
  861-873`, daemon at `VectorCollectionImpl.java:489-504`, prune at :1529-1589, keeping
  `retainGenerations`, default 2). Memory's `openPersistent` (`VectorCollectionIndex.java:289-297`)
  does not enable it, so no generation is ever deleted (#329).

## Questions

1. **Q1.** On main, how many generations and bytes does each write and each touching recall
   create, as a function of store size?
2. **Q2.** With touch no longer writing to the vector index, do recalls stop creating generations,
   with every ranking unchanged?
3. **Q3.** With vectors' pruner enabled, does the number of generation directories on disk stay
   bounded?

## Harness

`memory-bench/.../VectorCommitCadence.java`, run by `run.sh`. One store per cell: `MemoryStore`
over `VectorCollectionIndex.persistentIn(dir, 384)`, `Bm25TextIndex` and an in-memory document
store, with default `RetrievalSettings`. The fixture's records enter the collection in one commit
(`MemoryStore.reindex`). A seeded sequence of 200 operations follows. Each is a `remember` of a
record not yet stored, or a hybrid `recall` (k=10, `MemoryFilter.any()`, touch on, a fixed clock
advancing one second per operation) of the next dataset question in order. After every operation
the harness lists the collection directory: generation directories, the highest generation
number, total bytes, and the bytes of every generation the operation created. Every recall's
ranked ids go to `rankings.tsv`. Before closing, the harness waits 3 s so any background pruner
gets a chance (`settled`).

Embedder: `minilm-l6` (`second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
384-d), through the shared embedding cache. Embedding is outside the measured operations.

## Cells

| dataset | records in fixture | mixes |
|---|---|---|
| LongMemEval-S (`longmemeval_s_cleaned.json`, sha256 `d6f21ea9...a3c442`), one record per turn | 1,000 and 10,000 | write, recall |
| HotpotQA (HippoRAG distribution, sha256 `3ad9c0bc...cba6d`), one record per paragraph | 1,000 and 9,500 | write, recall |

HotpotQA's file holds 9,942 paragraphs, fewer than 10,000 plus the writes a run needs, so its large
cell is 9,500. Mix `write`: each operation is a write with probability 0.9. Mix `recall`: 0.1. Seed
1. Same seed means the same operation sequence in both arms.

## Arms

- **before**: this commit (origin/main plus the harness, no production change).
- **after**: the fix commit on this branch. Its hash is recorded in the result.

## Metrics (per cell, per arm, all from `raw/<arm>/<cell>/run.json` and `ops.csv`)

- generations created per write and per recall;
- bytes created per write and per recall (sum of the sizes of the generation directories an
  operation created);
- generation directories and bytes on disk after the last operation, and after the 3 s settle;
- peak bytes on disk;
- `rankings.tsv` sha256, and the number of recall lines that differ between arms.

Write and recall latency are recorded as a smoke check only. They come from a shared laptop and are
not results. Real timing belongs on the bench box and is not part of this record.

## Decision rule (frozen)

The fix is adopted when all of these hold:

1. **Parity.** `rankings.tsv` is byte-identical between arms in all eight cells.
2. **Recalls.** In the after arm, recalls create 0 generations in every cell.
3. **Bound.** In the after arm, settled generation directories are at most 2 in every cell.
4. **Writes.** In the after arm, each write still creates exactly one generation. This is stated as
   a check, not a gain: write cost is a vectors-side matter (a full rewrite per commit for `FLAT`),
   filed separately.

## Kill criterion

Any ranking difference in any cell rejects the change, whatever the byte savings.

## What this cannot test

- Crash recovery under the pruner: the harness does not kill the process. The pruner keeps the
  current generation plus one, which is vectors' own recovery walk-back window; this is covered by
  vectors' tests, not measured here.
- The server's document log (`memories.log`) is not on disk in this harness. It grows by one line
  per touched record either way, and is unchanged by this fix.
- Timing.

## Result (added after both arms ran; nothing above changed)

`results.md` and `summary.json` are generated by `summarize.py` from `raw/`, and `python3
summarize.py --check` verifies them. Arms: before `2fb35500` (origin/main plus the harness), after
`df3fb0ae` (the fix). Laptop: i7-9750H, macOS, JDK 25.0.3, vectors 0.1.32 (`raw/*/machine.txt`).

**The frozen rule passes in all eight cells. Adopted.**

- **Q1 (main).** Every write, and every recall that returned records, created one generation, a
  full copy of the collection: 2.9 to 3.9 MB per operation at 10^3 records and 23 to 30 MB at about
  10^4. Nothing was deleted, so after 200 operations the collection held 202 or 203 generation
  directories: 0.58 to 0.79 GB at 10^3 and 4.7 to 6.0 GB at about 10^4, from a 2.4 to 27.4 MB
  fixture.
- **Q2 (touch).** In the after arm, recalls created 0 generations in every cell (21 or 183 recalls
  per cell). Writes in the recall mix also got cheaper (3.5 to 3.9 MB per write down to 2.4 to 2.7
  at 10^3, 24.9 to 29.8 down to 22.7 to 27.4 at about 10^4): touches no longer leave tombstoned rows
  that every later generation carried until compaction.
- **Q3 (pruner).** Settled generation directories: 2 in every cell. Settled bytes: 4.9 to 6.4 MB at
  10^3 and 45 to 56 MB at about 10^4, 99% below main in every cell. Peak bytes during the run, which
  include generations written between pruner ticks: 14 to 28 MB and 106 to 194 MB.
- **Parity.** `rankings.tsv` is byte-identical between arms in all eight cells: 816 recall rankings,
  0 differing.
- **Writes unchanged.** Each write still writes one whole generation before it returns. That is
  vectors' full rewrite for `FLAT`, filed as integrallis/vectors#120.

## Addendum 2026-11-09: re-measurement on the linearized branch (protocol, before its data)

The run above measured `df3fb0ae`, which predates #344 (#338: recall's touch re-reads the stored
record and writes under the store's write lock). The branch was linearized onto main after #344
landed (`fix/339-vector-commit-cadence-r2`), and `touch` now combines both changes. This addendum
re-runs both arms on that code under the frozen protocol above. Cells, operations, seed, embedder,
metrics, decision rule and kill criterion are unchanged.

- **before-r2:** the r2 protocol commit `090472a5` (main `67386e2c`, which includes #344, plus the
  harness). Its `touch` still re-publishes to the vector index.
- **after-r2:** the r2 head, whose hash is recorded in `raw-r2/after/machine.txt`.
- The runner and summarizer are this addendum's versions. They differ from the frozen ones only in
  writing to `raw-r2/` (`RAW_NAME=raw-r2`) and producing `results-r2.md` and `summary-r2.json`, so
  the first run's `raw/`, `results.md` and `summary.json` are left as they were.
- Any difference from the first run is reported below as it is, and the first run is not
  re-scored.

### Addendum result (added after both r2 arms ran)

`results-r2.md` and `summary-r2.json` are generated by `summarize.py --raw raw-r2`. Arms:
before-r2 `090472a5`, after-r2 `5bfad1db` (`raw-r2/*/machine.txt`), same laptop.

**The frozen rule passes in all eight cells on the shipped code.** Against the first run:

- **Identical:** every count and byte figure in both arms is identical to the first run. That
  covers generations and bytes created per write and per recall, fixture bytes, settled generation
  directories and settled bytes. Every cell's `rankings.tsv` has the same sha256 in all four arms
  (first run before and after, r2 before and after): 816 of 816 recall rankings unchanged.
  #344's change to `touch` (re-read under the write lock) moved nothing this protocol measures.
- **Different:** the after arm's peak bytes, in 7 of 8 cells. At 10^3 they ran 14.5 to 26.5 MB
  (first run 14.5 to 28.1); at about 10^4, 113.5 to 167.3 MB (first run 105.9 to 193.5). The
  largest single change is LongMemEval-S 10^4 recall, 109.7 to 137.1 MB. Peak counts the
  generations written between two ticks of the 1-second pruner, so it depends on how operation
  timing falls against the ticks. It is not a deterministic quantity and the decision rule does not
  use it. Before-arm peaks are identical, because nothing is ever deleted there.
