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
not be the ones measured). Load then comes in two forms, both on the kept segments (the first
max(2, S/10) segments, never erased).

**Probes (the stall measurement).** For each erasure the runner starts three probe threads just
before calling `Memory.erase`; each waits 50 ms and then issues one operation:

- a long-term write, `Memory.remember` (admission: exact dedup, contradiction check, semantic
  dedup, then the write), unique text;
- a session append, `Memory.append`;
- a recall, `Memory.recall(..., k=10, any filter, touch=true)`.

A probe that arrives while the erasure holds a lock it needs waits for it, so its latency is the
stall an operation arriving at that moment sees. Ten probe rounds one second apart before the
first erasure, and ten after the last (three each at `large`, where a quiet write is projected to
take minutes), give each probe's quiet latency on the same store.

**Background load (realism, not the decision).** Paced closed-loop threads run throughout: a
memory writer at 0.5 operations per second, a session writer at 5 per second and a touching reader
at 0.5 per second. At `large` only the session writer runs, at 2 per second. The rates are low on
purpose. The pilot's disk numbers (below, "Changes after the pilot") show that every memory write
and every touching recall commits a whole new vector generation, a full copy of the collection,
and the baseline never deletes one, so the rate of those two threads decides how fast the baseline
fills the disk: at 10^5 records a generation is about 350 MB, at 10^6 about 3.5 GB. Before each
erasure the runner checks free space and stops erasing, recording `aborted`, below 20 GB.

Pacing is closed loop: the next operation is due one period after the last was due, or when the
last one ends if later, so a slow operation builds no backlog. A thread that cannot keep its rate
while the store is quiet is reported as `saturated`.

E segments are erased one at a time, in an order drawn from the seed, through
`Memory.erase(Principal.user(<seg>, "bench"), scope, requestId)`, with 1 s between erasures and
10 s of background-only load before the first and after the last. Every operation and every
erasure is written with its start and end `System.nanoTime()` offsets (`ops.csv`, `run.json`).

JVM: `-Xmx24g -Xms24g` for both arms, `--add-modules=jdk.incubator.vector`. Arm order alternates
by cell from the seed.

## Metrics (implemented only in `summarize.py`)

Percentiles are nearest-rank.

- **Erasure latency:** `t1 - t0` of `Memory.erase`, per erasure; p50, p95, max.
- **Writer stall (decision metric):** the latency (`end - start`) of each erasure's write probe
  and, separately, of its session-append probe; p50, p95 and max over erasures, beside the same
  probe's quiet p50 and p95.
- **Recall during erasure:** the latency of each erasure's recall probe, p50, p95, max, beside its
  quiet p50 and p95.
- **Background stall (reported, not gated):** for each erasure, the longest `end - start` of any
  background operation of a thread whose interval overlaps `[t0, t1]`; p50, p95, max over
  erasures, the number of erasures any operation overlapped, and the **excess** over that thread's
  quiet p95.
- **Quiet latencies:** each background thread's `end - start` outside every erasure window (after a
  2 s warm-up), p50 and p95, and its achieved rate. The quiet probe latencies and these are the
  ingest and recall latencies #328's overhead protocol reuses.
- **Disk:** bytes of `memories.log`, `sessions.log`, `vectors/`, the whole directory, and the
  number of vector generation directories, before the first erasure, before and after each
  erasure, and after the last.
- **Residue:** after the store is closed, every file under the data directory (vector generation
  files included) is scanned for the erased segments' markers; occurrences are counted per file.
  The same scan counts the **kept** segments' markers (`kept_plaintext`), which must still be there:
  an erasure that removed more than its segment would show here.
- **GC:** collector count and time accumulated during each erasure, so a GC pause is not read as
  lock contention.

### Validity gates (a cell that fails one is reported as invalid, not as a result)

- `open_reembedded == 0` for every run;
- no failed erasure and no failed probe or background operation in either arm;
- the `rewrite` arm leaves **zero** residue occurrences, and the `baseline` arm leaves some — the
  effect check that the two jars are what they say they are;
- both arms still hold the kept segments' markers (`kept_plaintext > 0`);
- every planned erasure ran (no `aborted` on low disk) in both arms.

A background thread whose quiet p95 exceeds its period is reported as `saturated`. It is not a
gate: the pacing is closed loop, so a slow thread builds no backlog, and the decision metric comes
from the probes, not from the background threads.

## Decision rule (PROPOSED, owner to confirm before data)

Anchor cell: **100000x100** (10^5 records in 1,000 segments of 100), `rewrite` arm.

> **Merge #325** if erasure p95 ≤ **5 s** and both writer-stall probes (the long-term write probe
> and the session-append probe) have p95 ≤ **1 s**.
> **Otherwise ship per-segment keys (#328) first**, and hold #325 or merge it with the store-size
> limit it implies written into `docs/rest-api.md` (owner's choice; see below).

Reasoning for the proposal:

- **Why stall, and why 1 s.** Because the lock is store-wide, the stall is paid by every tenant on
  the node, not by the requester of the erasure. A memory write is usually issued from inside an
  agent's turn; a pause of about a second is where an interactive exchange starts to feel stuck
  (a common UI heuristic, not something measured here). The writer stall and the erasure duration
  are expected to be close, since the compaction runs inside the lock; the rule names both because
  the session store's lock is a different lock with a different hold time. The probe measures the
  stall as an absolute latency, so it includes what the write costs anyway; the quiet probe
  latency is printed beside it, and if the quiet write alone is above 1 s at 10^5 (the pilot
  suggests a full-collection commit per write may get there) the rule fails for a reason #325 did
  not cause, which the owner should read as "#325 is not the bottleneck" rather than as a verdict
  against it.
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

1. **The stall became a probe.** The first draft measured stalls from three background threads at
   10 Hz each. On the laptop an open-loop schedule at that rate fell behind before any erasure ran,
   and the disk numbers below show that at 10 Hz the baseline would write hundreds of GB per mid
   cell. A probe per erasure measures the same stall with three operations.
2. **Background load became closed loop and slow**, and its saturation a report, not a gate.
3. **Stall excess was added** beside the raw background stall.
4. **A free-space guard and a lower `large` rate were added.** The disk numbers behind items 1, 2
   and 4 are byte counts from the pilot's artifacts, not timings:
   - each generation directory of the fixture's vector collection holds `idmap.bin`,
     `manifest.bin`, `metadata.bin` and `vectors.bin` (1000 x 768 x 4 = 3,072,000 bytes), and no
     graph file: memory opens the collection with the vectors builder's default index type, which
     is `FLAT` in vectors-db 0.1.32 (`javap -c` on `VectorCollectionBuilder.<init>`: `getstatic
     IndexType.FLAT`, `putfield indexType`);
   - after one baseline run of 1000x10 the collection held 304 generation directories and
     1,472,638,434 bytes, from 3,532,701 bytes and 2 generations before it
     (`raw/smoke-laptop-draft1/1000x10/baseline/run.json`, `disk_before`, `disk_after`; that
     draft pilot ran the 10 Hz background design, at the commit its `machine.txt` names).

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
