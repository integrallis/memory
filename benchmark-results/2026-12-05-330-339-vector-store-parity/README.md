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

## Result (added after the run; nothing above changed)

Run 2026-12-06 04:24 to 06:44 UTC on the i7-9750H laptop (`raw/*/machine.txt`), five arms by eight
cells, every cell exit 0, none near the 1,200 s limit (longest 492 s, `raw/*/timing.txt`); about
2 h 20 min of wall time, local, no spend, no hosted model. Every number below is printed by
`summarize.py` from `raw/`; the block between the rules is its output, verbatim.

---

Arms (from raw/<arm>/machine.txt):

| arm | commit | vectors | harness sha256 | worktree changes outside the harness |
|---|---|---|---|---|
| pre-379 | 1a02e476 | 0.1.32 | c718eee40fcd | 0 |
| post-379 | 35f41b33 | 0.1.32 | c718eee40fcd | 0 |
| pre-516 | 44ea3ddd | 0.1.36 | c718eee40fcd | 0 |
| post-516 | 4b5cccc1 | 0.1.36 | c718eee40fcd | 0 |
| main | 4249cc77 | 0.1.36 | c718eee40fcd | 0 |

#330: record text in the collection directory, size, and ranking parity (pre-379 against post-379):

| cell | text found pre-379 | post-379 | pre-516 | post-516 | main | fixture MB pre-379 | fixture MB post-379 | settled MB pre-379 | settled MB post-379 | recall rankings | differing |
|---|---|---|---|---|---|---:|---:|---:|---:|---:|---:|
| longmemeval-s-1000-write | 193/193 | 0/193 | 0/193 | 0/193 | 0/193 | 2.71 | 1.77 | 6.40 | 4.16 | 21 | 0 |
| longmemeval-s-1000-recall | 200/200 | 0/200 | 0/200 | 0/200 | 0/200 | 2.71 | 1.77 | 5.51 | 3.59 | 183 | 0 |
| longmemeval-s-10000-write | 200/200 | 0/200 | 0/200 | 0/200 | 0/200 | 27.40 | 17.67 | 55.78 | 35.96 | 21 | 0 |
| longmemeval-s-10000-recall | 197/197 | 0/197 | 0/197 | 0/197 | 0/197 | 27.40 | 17.67 | 54.88 | 35.39 | 183 | 0 |
| hotpotqa-1000-write | 197/197 | 0/197 | 0/197 | 0/197 | 0/197 | 2.40 | 1.81 | 5.68 | 4.26 | 21 | 0 |
| hotpotqa-1000-recall | 170/170 | 0/170 | 0/170 | 0/170 | 0/170 | 2.40 | 1.81 | 4.88 | 3.68 | 183 | 0 |
| hotpotqa-9500-write | 198/198 | 0/198 | 0/198 | 0/198 | 0/198 | 22.69 | 17.17 | 46.21 | 34.99 | 21 | 0 |
| hotpotqa-9500-recall | 199/199 | 0/199 | 0/199 | 0/199 | 0/199 | 22.69 | 17.17 | 45.46 | 34.41 | 183 | 0 |

#339: what a write adds to the collection directory, and ranking parity (pre-516, post-516, main):

| cell | writes | generations per write pre-516 | post-516 | main | bytes grown per write pre-516 | post-516 | main | settled MB pre-516 | post-516 | main | differing pre-516 vs post-516 | pre-516 vs main |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| longmemeval-s-1000-write | 179 | 1.000 | 0.000 | 0.000 | 1,966,695 | 1,894 | 1,894 | 4.25 | 2.14 | 2.14 | 0 | 0 |
| longmemeval-s-1000-recall | 17 | 1.000 | 0.000 | 0.000 | 1,820,623 | 1,898 | 1,899 | 3.67 | 1.84 | 1.84 | 0 | 0 |
| longmemeval-s-10000-write | 179 | 1.000 | 0.000 | 0.000 | 18,208,186 | 1,892 | 1,892 | 36.74 | 18.38 | 18.38 | 0 | 0 |
| longmemeval-s-10000-recall | 17 | 1.000 | 0.000 | 0.000 | 18,062,216 | 1,895 | 1,895 | 36.15 | 18.08 | 18.08 | 0 | 0 |
| hotpotqa-1000-write | 179 | 1.000 | 0.000 | 0.000 | 2,011,983 | 1,915 | 1,915 | 4.35 | 2.19 | 2.19 | 0 | 0 |
| hotpotqa-1000-recall | 17 | 1.000 | 0.000 | 0.000 | 1,862,420 | 1,914 | 1,914 | 3.75 | 1.88 | 1.88 | 0 | 0 |
| hotpotqa-9500-write | 179 | 1.000 | 0.000 | 0.000 | 17,699,866 | 1,914 | 1,914 | 35.73 | 17.88 | 17.88 | 0 | 0 |
| hotpotqa-9500-recall | 17 | 1.000 | 0.000 | 0.000 | 17,550,407 | 1,918 | 1,918 | 35.13 | 17.57 | 17.57 | 0 | 0 |

Rankings sha256 per cell (first 12 hex; equal prefixes in a row mean byte-identical rankings.tsv):

| cell | pre-379 | post-379 | pre-516 | post-516 | main |
|---|---|---|---|---|---|
| longmemeval-s-1000-write | 68baa603e108 | 68baa603e108 | 68baa603e108 | 68baa603e108 | 68baa603e108 |
| longmemeval-s-1000-recall | 2f4896683517 | 2f4896683517 | 2f4896683517 | 2f4896683517 | 2f4896683517 |
| longmemeval-s-10000-write | 1b7cf99033fc | 1b7cf99033fc | 1b7cf99033fc | 1b7cf99033fc | 1b7cf99033fc |
| longmemeval-s-10000-recall | 4929de2739fd | 4929de2739fd | 4929de2739fd | 4929de2739fd | 4929de2739fd |
| hotpotqa-1000-write | 050601b52639 | 050601b52639 | 050601b52639 | 050601b52639 | 050601b52639 |
| hotpotqa-1000-recall | 7976f65521d2 | 7976f65521d2 | 7976f65521d2 | 7976f65521d2 | 7976f65521d2 |
| hotpotqa-9500-write | e6881ccb7e0c | e6881ccb7e0c | e6881ccb7e0c | e6881ccb7e0c | e6881ccb7e0c |
| hotpotqa-9500-recall | 9a7470aa73f8 | 9a7470aa73f8 | 9a7470aa73f8 | 9a7470aa73f8 | 9a7470aa73f8 |

#330 decision rule:
- scan sensitivity (pre-379 finds text in every cell): PASS
- text gone (0 found in post-379, pre-516, post-516 and main, every cell): PASS
- ranking parity pre-379 vs post-379, every cell: PASS

#339 decision rule:
- ranking parity pre-516 vs post-516 vs main, every cell: PASS
- bytes grown per write lower than pre-516 in post-516 and main, every cell: PASS

Ratios (from the tables above):
- #330 fixture size cut by dropping text, pre-379 to post-379: 24.3 % to 35.5 % over 8 cells
- #339 bytes grown per write, pre-516 over post-516, 10^3 records: 959x to 1,051x over 4 cells
- #339 bytes grown per write, pre-516 over main, 10^3 records: 959x to 1,051x over 4 cells
- #339 bytes grown per write, pre-516 over post-516, about 10^4 records: 9,152x to 9,625x over 4 cells
- #339 bytes grown per write, pre-516 over main, about 10^4 records: 9,150x to 9,624x over 4 cells

Rankings against E129's recorded rankings for the same cell (E129 raw/after/<cell>/run.json):

| cell | E129 sha256 | this record, every arm | equal | positions differing (pre-379 vs E129) |
|---|---|---|---|---|
| longmemeval-s-1000-write | 8df04c442ffd | 68baa603e108 | no | 5 |
| longmemeval-s-1000-recall | 2f4896683517 | 2f4896683517 | yes | 0 |
| longmemeval-s-10000-write | 95d9ef8fd735 | 1b7cf99033fc | no | 8 |
| longmemeval-s-10000-recall | d03292f5d57d | 4929de2739fd | no | 48 |
| hotpotqa-1000-write | 050601b52639 | 050601b52639 | yes | 0 |
| hotpotqa-1000-recall | 962304fd63da | 7976f65521d2 | no | 3 |
| hotpotqa-9500-write | e6881ccb7e0c | e6881ccb7e0c | yes | 0 |
| hotpotqa-9500-recall | 4d8c7785024d | 9a7470aa73f8 | no | 3 |

E129 agreement: 3 of 8 cells byte-identical

---

**Both frozen rules pass.**

- **#330, text.** Before PR #379 every sampled stored text was on disk in every cell (170 to 200
  of 170 to 200 sampled); from PR #379 on, none in any cell of any of the four later arms. The scan
  is not blind: it finds what the pre-379 build wrote.
- **#330, size.** Dropping the text cut the collection by the share the "Ratios" block prints: fixture 2.71 to 1.77 MB and
  27.40 to 17.67 MB on LongMemEval-S, 2.40 to 1.81 MB and 22.69 to 17.17 MB on HotpotQA; settled
  bytes by the same proportion (table above, `fixtureBytes` and `settledBytes` in each
  `run.json`).
- **#339, writes.** Before PR #516 every write wrote one whole generation: 1.8 to 2.0 MB per write
  at 10^3 records and 17.6 to 18.2 MB at about 10^4. With the write log, a write added 1,892 to
  1,918 bytes to the directory and created no generation in 200 operations, whatever the store
  size, by the factors the "Ratios" block prints. Settled
  bytes halved in every cell. No log fold
  happened within 200 operations, so a fold's cost is not in these means.
- **Parity.** Every cell's `rankings.tsv` is byte-identical across all five arms: 816 recall
  rankings, 0 differing, across vectors 0.1.32 and 0.1.36.
- **Against E129: 3 of 8 cells match, the other 5 differ (corrected 2026-12-06).** As first
  published this said the sha256 prefixes match E129's recorded rankings for the same cells. They
  match in only 3 of 8 (the E129 table above). In the other 5, 3 to 48 recall lines differ from
  E129's `rankings.tsv`, by swaps between near-tied neighbours (for example positions 8 and 9).
  E129 ran the same harness at `df3fb0ae`; the earliest arm here is `1a02e476`, 196 commits later.
  Something in those commits changed the order of near ties. **This divergence is unexplained**:
  it is not localised to a commit, and it does not affect either rule, which compares arms of this
  record with each other, all run under one harness.
- **Not measured: latency.** #339's "latency reduced by a stated amount" is still open and needs a
  dedicated box; the `smoke*Ms` fields in `run.json` are laptop smoke values, not results.

## Run commits (added 2026-12-06)

The project merges by rebase, so a branch commit's sha does not survive the merge.
- **The harness every arm ran.** It came from this branch's `b93f7351` (`harness-from` in each
  `raw/<arm>/machine.txt`). That commit is kept at the durable ref
  `refs/records/2026-12-05-330-339-vector-store-parity` (`git fetch origin
  'refs/records/*:refs/records/*'`). On main it becomes the rebased commit "#330/#339: the
  record's runner, with the protocol's stop rule enforced", with the same subject and change.
- **The five arm commits.** `1a02e476`, `35f41b33`, `44ea3ddd`, `4b5cccc1` and `4249cc77` are
  already on main and need no ref.
