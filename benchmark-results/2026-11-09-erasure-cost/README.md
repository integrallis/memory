# #325 erasure cost: what does compacting on erasure cost, and who waits for it?

Protocol written and committed before any measured run. Results are added after the run in a
separate section and do not change anything above it. The decision thresholds below are
**proposed**; the owner confirms or changes them before the first measured run, by committing
`thresholds.json` with `"confirmed": true`. `summarize.py` refuses to apply a rule that is not
confirmed.

## Question

PR #325 (branch `fix/317-erase-compacts`, head `b442cee5`) makes segment erasure remove the erased
bytes from disk. `MemoryStore.erase` now calls `documents.compact()` and `index.compact()` after
its deletions, inside `synchronized (writeLock)` (`memory-core/.../core/MemoryStore.java:3884`,
the calls at `:3916-3917` on that branch). `WorkingMemorySessions.erase` calls
`documents.compact()` on the session store inside the segment's exclusion. Each compaction rewrites
the whole store:

- `FileDocumentStore.compact` writes every live entry to `<log>.compact`, forces it, renames it over
  the log and forces the directory, holding the store's own write lock throughout;
- `VectorCollectionIndex.compact` commits, runs `collection.compact()` (a new generation of the
  live documents), then deletes every other generation directory.

The PR states the cost is unmeasured and grows with the store, not the segment. The owner asked
for it to be timed before merging. This run measures:

1. erasure latency, p50 and p95, against store size and segment size;
2. the stall a concurrent writer sees during an erasure, for long-term memory writes and for
   session appends separately;
3. recall latency during an erasure, against recall latency outside one;
4. bytes on disk before and after.

### Why concurrent writers matter more than the erasure itself

The write lock in `MemoryStore` is one lock per store, not per segment. Every admission takes it.
So during an erasure's compaction every tenant's memory writes on that node wait, not only the
erased subject's. The session store's compaction holds `FileDocumentStore`'s write lock, which
every session append in the store takes. Recall with `touch=true`, the server's default
(`memory-server/.../api/dto/SearchRequest.java:95-97`), writes the access time back through
`documents.put` and `index.upsertRecord` (`MemoryStore.java:4005-4009`), so a touching recall waits
on the same two stores.

## Arms

| arm | code | what erasure does |
|---|---|---|
| `baseline` | `76e8a92e`, the parent of #325's only commit (main when #325 branched) | deletes keys and tombstones vectors; no compaction |
| `rewrite` | #325 head `b442cee5`, plus this record's bench commits | the above, then compacts `memories.log`, `sessions.log` and the vector collection under the lock |

The baseline is a cost reference, not a competitor: it certifies `PHYSICAL_DELETE` while the bytes
stay on disk (#317). No decision below depends on beating it. The bench commits on the `rewrite`
branch touch only `memory-bench/` and `benchmark-results/`; `run.sh prepare` refuses to build if
any measured module has uncommitted changes, and records the sha256 of `memory-core`,
`memory-store-embedded`, `memory-store-vectors`, `memory-facade` and `memory-bench` for each arm
in `MANIFEST`. It refuses if both arms carry the same `memory-core` jar.

The runner (`memory-bench/.../bench/ErasureCost.java`) uses only API present on both commits, so
`prepare` builds the baseline by copying this runner and the bench build file (which differs from
the baseline's only by the `memory-facade` dependency line, checked) into a detached worktree at
`76e8a92e`. Each run records which arm its jar is from the jar's own classes: whether
`DocumentStore` has `compact()`. The label is never trusted.

## Store construction (fixtures)

`ErasureCost fixture` builds one store per cell, in a data directory laid out as the server lays it
out with `memory.server.data-dir` set and `memory.server.index=vectors`
(`MemoryServerConfig.java:554-561, 754-787`): `memories.log`, `sessions.log`, `vectors/`.

- **Records:** N records in N/R segments (`MemoryScope.of("bench", "u<seg>")`), written through
  `MemoryStore.remember`, the direct write path. Each record is a semantic memory with
  `authority=HUMAN`.
- **Text:** unique user turns of LongMemEval-S (`longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`, MIT; published, nobody here
  wrote it), in file order, cycled: 93,931 unique turns, mean 248 bytes. Each record's text gets a
  unique suffix `[r<id>]`, which the residue scan looks for. The data is not committed here.
- **Sessions:** one working-memory session per segment, 10 user turns, appended one at a time
  through `Memory.append`, so `sessions.log` holds what the product writes (each append re-encodes
  the session). Each turn carries a marker `[t<seg>_<turn>]`.
- **Vectors:** synthetic. A Gaussian unit vector seeded by the sha256 of the text, 768 dimensions
  (the server's `gemma` tier dimension). No model is opened. The collection is built by the
  restart path the server takes: open the facade over the data directory with
  `VectorCollectionIndex.persistentIn`, call `reindexAll()`, which embeds every record the index
  lacks and commits once.
- **Not in the primary grid:** the audit journal (off unless `memory.server.audit.journal` is set,
  `MemoryServerConfig.java:511`), attachments, consolidation tiers.

Each fixture is built once by the baseline jar and copied (`cp -a`, then `sync`) before every arm,
so both arms start from byte-identical directories.

## Grid

Cells are `<records>x<records per segment>`. A cell needs at least 10 segments.

| tier | cells | erasures per arm | gate |
|---|---|---|---|
| `smoke` | 1000x10, 1000x100 | 20 (capped at the erasable segments) | laptop only; proves the harness end to end; no timing claim |
| `small` | 1000x10, 1000x100, 10000x10, 10000x100, 10000x1000 | 20 | runs on the box first |
| `mid` | 100000x10, 100000x100, 100000x1000 | 20 | refuses to start until `summary-small.json` exists |
| `large` | 1000000x10, 1000000x100, 1000000x1000 | 5 | refuses to start until `summary-mid.json` exists, so hours are re-projected from `mid` on the same box before any `large` spend |

At `large`, 5 erasures per arm bound the cost; with 5 samples the reported p95 is the maximum, and
the summary says so.

## Load during erasure

`ErasureCost run` opens a copy of the fixture through the `Memory` facade composed as the server
composes it (`persistentIn(dir)` plus `vectorIndex(VectorCollectionIndex.persistentIn(...))`), calls
`reindexAll()` and **refuses to continue if it re-embedded anything** (the fixture's vectors would
not be the ones measured). It then starts three paced load threads on the kept segments (the first
max(2, S/10) segments, never erased):

- **memory writer:** `Memory.remember` (admission: exact dedup, contradiction check, semantic dedup,
  then the write), unique text, 10 operations per second target (2 at `large`);
- **session writer:** `Memory.append` to a session that rolls over every 20 turns, 10 per second
  (2 at `large`);
- **reader:** `Memory.recall(..., k=10, any filter, touch=true)`, 10 per second (2 at `large`).

The rate is lower at `large` because of what the pilot's disk numbers showed (below, "Changes
after the pilot"): every memory write and every touching recall commits a whole new vector
generation, so the load rate decides how fast the baseline, which never deletes a generation,
fills the disk. Before each erasure the runner checks free space and stops erasing, recording
`aborted`, below 20 GB.

Pacing is closed loop: the next operation is due one period after the last was due, or when the
last one ends if later. An operation blocked behind an erasure is charged its own wait. The smoke
pilot showed why this is closed loop: on a laptop an open-loop schedule at 10 Hz fell behind before
any erasure ran, because the product's write path and its touching recall each commit a vector
generation. A thread that cannot keep up while the store is quiet is reported as `saturated`.

After 10 quiet seconds, E segments are erased one at a time, in an order drawn from the seed,
through `Memory.erase(Principal.user(<seg>, "bench"), scope, requestId)`, with 1 s between
erasures, then 10 more quiet seconds. Every operation and every erasure is written with its
start and end `System.nanoTime()` offsets (`ops.csv`, `run.json`).

JVM: `-Xmx24g -Xms24g` for both arms, `--add-modules=jdk.incubator.vector`. Arm order alternates
by cell from the seed.

## Metrics (implemented only in `summarize.py`)

Percentiles are nearest-rank.

- **Erasure latency:** `t1 - t0` of `Memory.erase`, per erasure; p50, p95, max.
- **Writer stall:** for each erasure, the longest `end - start` of any operation of that writer
  whose interval overlaps `[t0, t1]`; then p50, p95 and max of that over erasures. Reported
  separately for the memory writer and the session writer, with the number of erasures that any
  operation overlapped. Also reported: the **stall excess**, the same per-erasure maximum less that
  thread's quiet p95, which is the part the erasure added on top of what the load costs anyway. The
  decision rule reads the raw stall, which is what a writer experiences.
- **Recall during erasure:** `end - start` of reader operations overlapping any erasure window,
  p50 and p95, beside the same for reader operations outside every window (after a 2 s warm-up).
- **Quiet latencies:** each thread's `end - start` outside every erasure window, p50 and p95, and
  its achieved rate. (These are also the ingest and recall latencies #328's overhead protocol uses.)
- **Disk:** bytes of `memories.log`, `sessions.log`, `vectors/`, the whole directory, and the
  number of vector generation directories, before the first erasure, before and after each
  erasure, and after the last.
- **Residue:** after the store is closed, every file under the data directory (vector generation
  files included) is scanned for the erased segments' markers; occurrences are counted per file.
- **GC:** collector count and time accumulated during each erasure, so a GC pause is not read as
  lock contention.

### Validity gates (a cell that fails one is reported as invalid, not as a result)

- `open_reembedded == 0` for every run;
- no failed erasure and no failed load operation in either arm;
- the `rewrite` arm leaves **zero** residue occurrences, and the `baseline` arm leaves some — the
  effect check that the two jars are what they say they are;
- every planned erasure ran (no `aborted` on low disk) in both arms.

A load thread whose quiet p95 exceeds its period is reported as `saturated`. It is not a gate: the
pacing is closed loop, so a slow thread builds no backlog, and the pilot showed that the memory
writer and the touching reader cannot reach 10 Hz even on a 1,000-record store, because each of
their operations commits a full vector generation.

## Decision rule (PROPOSED, owner to confirm before data)

Anchor cell: **100000x100** (10^5 records in 1,000 segments of 100), `rewrite` arm.

> **Merge #325** if erasure p95 ≤ **5 s** and both writer stalls (memory and session) p95 ≤ **1 s**.
> **Otherwise ship per-segment keys (#328) first**, and hold #325 or merge it with the store-size
> limit it implies written into `docs/rest-api.md` (owner's choice; see below).

Reasoning for the proposal:

- **Why stall, and why 1 s.** Because the lock is store-wide, the stall is paid by every tenant on
  the node, not by the requester of the erasure. A memory write is usually issued from inside an
  agent's turn; a pause of about a second is where an interactive exchange starts to feel stuck
  (a common UI heuristic, not something measured here). The writer stall and the erasure duration
  are expected to be close, since the compaction runs inside the lock; the rule names both because
  the session store's lock is a different lock with a different hold time.
- **Why 5 s for the erasure.** The erase call is a synchronous HTTP request. Erasures also come in
  batches: offboarding a tenant of 1,000 users is 1,000 erasures, each rewriting the whole store,
  so the store is rewritten S times for S segments. At 5 s each that is about 83 minutes of
  serialized rewriting for a 1,000-user tenant on a 10^5-record node, during which the node's
  writers stall in 5 s pulses. That is the most this proposal treats as acceptable without #328.
- **Why 10^5.** It is the middle of the grid and the size at which a 1,000-segment node holds 100
  memories per subject. No measurement here says what size a deployment has; the owner should move
  the anchor if a different size is the one that matters.
- **The other cells** are reported, not gated. If the `large` tier runs, a `rewrite` stall p95 above
  30 s at 10^6 should be written down as a size limit whatever the verdict.

What the owner decides if the rule says "#328 first": #325 makes the certificate truthful; holding
it keeps `main` certifying `PHYSICAL_DELETE` for bytes that are still on disk. Merging it with a
documented store-size ceiling and building #328 next is the alternative to holding it.

## What this run cannot test (no data, not no effect)

- **Real embeddings.** Synthetic random vectors carry no cluster structure. With the default `FLAT`
  index, compaction copies vectors rather than building a graph, so this should not move the
  erasure cost; recall latency over a flat scan does not depend on the vectors' values either. An
  HNSW-configured collection is not measured.
- **A long-lived store's generations.** The fixture's collection is built in one commit. On `main`
  a running server adds a generation per write and never deletes one (#325 follow-ups), so the
  baseline's disk numbers understate what a long-lived `main` store holds, and the `rewrite` arm's
  first erasure on a real store deletes more directories than it does here.
- **Cold page cache.** The fixture copy leaves the files in the page cache. A store that has been
  open for days has its own cache state.
- **Remanence below the file layer** (file-system journal, SSD blocks, backups). No rewrite reaches
  it; #328 is the proposal that does.
- **The audit journal's redaction**, which rewrites the journal on erasure on both arms (#309); it
  is off in the server's default configuration and off here.
- **One box type.** The numbers are this box's numbers.

## Running it

```bash
# local: build both arms
WORK=/tmp/erasure-work ./run.sh prepare
# box (bundle and longmemeval-s.json copied to /root/erasure-work):
./run.sh machine
./run.sh fixtures small && ./run.sh runs small && ./run.sh summarize small
./run.sh fixtures mid   && ./run.sh runs mid   && ./run.sh summarize mid
# re-project hours from summary-mid before:
./run.sh fixtures large && ./run.sh runs large && ./run.sh summarize large
```

Box operations follow the bench-box routine (control record before provisioning, firewall from
the operator address only, `delete-by` label, delete and re-audit after). Raw artifacts land in
`raw/box/`; `raw/smoke-laptop/` holds the pilot, which is a harness check and nothing else.

## Changes after the pilot, before any measured run

The smoke pilot (laptop, 1000x10 and 1000x100, both arms) ran the harness end to end. Its
timings are not results. What it changed in this protocol, all before any box run:

1. **Load pacing became closed loop.** An open-loop schedule at 10 Hz fell behind on the laptop
   before any erasure ran.
2. **The saturation gate became a report.** See "Validity gates".
3. **Stall excess was added** beside the raw stall.
4. **A free-space guard and a lower `large` rate were added**, because of the disk numbers. These
   are byte counts from the pilot's artifacts, not timings:
   - each generation directory of the fixture's vector collection holds `idmap.bin`,
     `manifest.bin`, `metadata.bin` and `vectors.bin` (1000 x 768 x 4 = 3,072,000 bytes), and no
     graph file: memory opens the collection with the vectors builder's default index type, which
     is `FLAT` in vectors-db 0.1.32 (`javap -c` on `VectorCollectionBuilder.<init>`: `getstatic
     IndexType.FLAT`, `putfield indexType`);
   - after one baseline run of 1000x10 the collection held 289 generation directories and
     1,388,069,114 bytes, from 3,532,701 bytes and 2 generations before it
     (`raw/smoke-laptop/1000x10/baseline/run.json`, `disk_before`, `disk_after`).

   So on `main` today **every write and every touching recall rewrites the whole vector
   collection** as a new generation and keeps the old one. At 10^6 records that is about 3 GB of
   `vectors.bin` per commit. This bears on the question: the vector part of #325's erasure cost is
   one more full-collection commit of the kind every write already makes; what #325 adds that
   writes do not is the two log rewrites, the deletion of old generations, and holding
   `MemoryStore`'s write lock across all of it. (#325's description mentions "the graph merge";
   with `FLAT` there is no graph.)

## Pilot and projection

See `PROJECTION.md` (generated by `project.py` from `raw/smoke-laptop/`). The pilot ran on the
development laptop to prove the harness works end to end. Its timings are not results and appear
nowhere except as inputs to that projection.
