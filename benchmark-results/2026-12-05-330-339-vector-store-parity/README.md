# #330 and #339: vector store size, record text on disk, and ranking parity

Status: **protocol frozen 2026-12-05, before any run.** Everything above "Result" was committed
and pushed before any of this record's data existed. The result section is added after the run
and changes nothing above it.

## What is open

- **#330, step 4.** "Measure store size before and after, and recall parity on two datasets (it
  must be identical, since text isn't used). Protocol committed before data." PR #379 stopped
  passing record text to the vector collection; no record measured it.
- **#339, acceptance.** "Recall results byte-identical before and after (the same ranking on both
  datasets); disk and latency reduced by stated amounts." E129
  (`benchmark-results/2026-11-09-vector-commit-cadence/`) measured the recall-side fix (PR #356).
  PR #516 replaced the full collection rewrite per write with a write log; its ranking parity was
  not re-run and its disk numbers are test output in a PR body, not a record.

Latency is not part of this record: it needs a dedicated box (#339's plan), and a shared laptop's
timings are not results. #339's latency half stays open.

## Questions

1. **Q1 (#330).** Does the vector collection still hold record text after PR #379, and what did
   removing it change in bytes on disk?
2. **Q2 (#330).** Are recall rankings byte-identical with and without the text?
3. **Q3 (#339).** How many generations and how many bytes does a write add to the collection
   directory with the write log (PR #516), against the full rewrite before it?
4. **Q4 (#339).** Are recall rankings byte-identical with and without the write log?

## Arms (each a commit, recorded in `raw/<arm>/machine.txt`)

| arm | commit | what it is |
|---|---|---|
| `pre-379` | `1a02e476` | first parent of PR #379's merge: text stored, a full generation per write |
| `post-379` | `35f41b33` | PR #379's merge: text no longer stored |
| `pre-516` | `44ea3ddd` | first parent of PR #516's merge: no text, a full generation per write |
| `post-516` | `4b5cccc1` | PR #516's merge: the write log |
| `main` | `4249cc77` | origin/main when this protocol was frozen |

`pre-379` and `post-379` run vectors 0.1.32; the other three run vectors 0.1.36
(`gradle.properties` at each commit, copied into `machine.txt`). Each pair (#379, #516) therefore
differs only by its PR; cross-pair comparisons are descriptive.

**One harness for every arm.** Each arm runs in a detached worktree at its commit. The harness
file, `memory-bench/.../VectorCommitCadence.java`, is byte-identical at all five commits (sha256
`c0af1e04f66f…`); this record adds two measurements to it (below) on its own branch, and the runner
copies that one file into every arm's worktree before building, so every arm measures with the same
code. The sha256 of the harness each arm ran is written to its `machine.txt`. Nothing else in an
arm's worktree is changed.

## Harness

E129's, unchanged in every operation it performs: one store per cell, `MemoryStore` over
`VectorCollectionIndex.persistentIn(dir, 384)`, `Bm25TextIndex` and an in-memory document store,
default `RetrievalSettings`; the fixture enters the collection in one commit (`reindex`); a seeded
sequence of 200 operations follows, each a `remember` of a record not yet stored or a hybrid
`recall` (k=10, touch on, clock advancing one second per operation); every recall's ranked ids go
to `rankings.tsv`; a 3 s settle before close.

Added by this record (they read the directory and change nothing the store does):

- **`bytes_grown` per operation** (`ops.csv`, last column; `bytesGrownByWrites` /
  `bytesGrownByRecalls` in `run.json`): over every entry of the collection directory, the sum of
  its size increase since the previous operation, a new entry counting in full. E129's
  `bytes_created` counts only new generation directories, so it reads 0 for a write that appends
  to a log file; `bytes_grown` sees the append. It is a lower bound on bytes written: a file
  rewritten in place at the same size counts 0.
- **Raw-byte text scan** (`run.json`: `textScanSampled`, `textScanFound`, `textScanMinBytes`):
  after the store closes, every file under the collection directory is read, and a deterministic
  sample of the records stored in the cell (every n-th of fixture plus writes, at most 200, only
  texts of at least 40 UTF-8 bytes so a short common string cannot match by accident) is searched
  for verbatim as UTF-8 bytes. `textScanFound` is how many sampled texts were found.

Embedder: `minilm-l6` (`second-state.all-minilm-l6-v2-embedding-gguf.q4_k_m:2.0.0-q4_k_m.2`,
384-d) through the shared embedding cache, as E129. Every vector this harness needs was embedded
for E129 (same seed, same records); a cache miss is embedded locally with the same model.

## Cells

E129's eight: LongMemEval-S (`longmemeval_s_cleaned.json`) at 1,000 and 10,000 records, HotpotQA
(HippoRAG distribution) at 1,000 and 9,500, each under mix `write` (0.9 writes) and `recall` (0.1
writes), seed 1. Both datasets are published; nobody here authored them.

## Metrics (per cell, per arm, from `raw/<arm>/<cell>/run.json`, `ops.csv`, `rankings.tsv`)

- fixture bytes (the collection after the one-commit reindex);
- generations created per write and per recall;
- bytes grown per write and per recall (mean);
- settled bytes and generation directories after the 3 s settle;
- text scan: sampled, found;
- `rankings.tsv` sha256, and recall lines that differ between the arms of a pair.

## Decision rule (frozen)

**#330 (pair `pre-379` / `post-379`, plus every later arm):**

1. **Scan sensitivity.** `pre-379` finds sampled text in every cell. If it finds none in some cell,
   the scan is blind there and #330's text result is void for that cell.
2. **Text gone.** `post-379`, `pre-516`, `post-516` and `main` find 0 sampled texts in every cell.
3. **Parity.** `rankings.tsv` is byte-identical between `pre-379` and `post-379` in all eight
   cells.
4. **Size.** Fixture and settled bytes, `pre-379` against `post-379`, are reported per cell as
   measured. No threshold: the stated amount is the measurement.

**#339 (pair `pre-516` / `post-516`, `main` beside it):**

1. **Parity.** `rankings.tsv` is byte-identical between `pre-516`, `post-516` and `main` in all
   eight cells.
2. **Writes.** In `post-516` and `main`, mean bytes grown per write is lower than in `pre-516` in
   every cell. The reduction is reported per cell as measured.
3. Generations created per write and settled bytes are reported as measured.

## Kill criterion

Any ranking difference within a pair, in any cell, fails that issue's parity criterion. It is
reported as a failure with the differing lines, whatever the byte savings, and the issue stays open.

## Stop rule (enforced by `run.sh`, not by whoever watches it)

- Each cell runs under a 1,200 s wall limit; on overrun its process group is killed and the cell
  is recorded as `timeout` in `raw/<arm>/timing.txt`.
- An arm whose two cells have timed out stops; its remaining cells are not run.
- The whole run stops after 6 hours of wall time from its first cell.
- A cache miss is embedded locally with the same model and is not a stop; it costs wall time inside
  the cell's limit. No hosted model is used anywhere.

## What this cannot test

- **Latency** (write and recall p50/p95), and `scoreLogged` scan cost as a function of log fill:
  a dedicated box is needed. `smokeWriteMeanMs` / `smokeRecallMeanMs` stay in `run.json` as E129
  wrote them; they come from a shared laptop and are not results.
- **The server's document log** (`memories.log`) and the text index: not in the collection
  directory; this record measures the vector collection only.
- **Bytes written in place** at the same size (see `bytes_grown`): not seen.
- **Crash recovery** of the write log: covered by the PR #516 tests, not here.
- **Text in a collection written before PR #379 and reopened on main** (the legacy rewrite): the
  harness starts every cell from an empty directory. `LegacyTextTest` covers it.

## Run

    benchmark-results/2026-12-05-330-339-vector-store-parity/run.sh
    python3 benchmark-results/2026-12-05-330-339-vector-store-parity/summarize.py
