# Asynchronous erasure (#317): what the erase call, the purge pass and its pulse cost

Protocol written and committed before any measured run. Results are added after the run in a
separate section and change nothing above it. The thresholds below were **confirmed by the owner
on 2026-11-09, as proposed**, before any measured run (`thresholds.json`, `"confirmed": true`, in
its own commit).

**History.** The first version of this protocol timed #325's inline design, where every erase call
rewrote the whole store under the write lock. On 2026-11-09 the owner changed the design, before
any measured run: an erase call now **hides** its segment at once, and **one background pass**
later purges every pending segment, within 24 h, and writes a completion record. #325 is being
reworked into that on `fix/317-erase-async-purge`. This protocol replaces the inline one. The inline
pilots stay in `raw/` as history (`raw/README.md`), and so do the byte counts in "What the pilots
showed", which hold under either design.

## Question

1. How long does the erase call take, now that it only hides?
2. How long does a purge pass take, against store size and against how many segments are pending
   (1, 10, 100 and 1,000 batched)?
3. While the purge runs, how long does a write, a session append or a recall wait (the purge
   pulse)?
4. How many bytes are on disk before hiding, after hiding and after the purge?
5. After the purge, is any erased byte still on disk?

The binding question is 3. The pass purges every pending segment, so its cost is no longer paid by
the subject's request but by whoever writes while it runs. If it holds `MemoryStore`'s write lock
(one lock per store, which every admission takes) for the whole pass, every tenant on the node
stalls for the whole pass.

## Arms

| arm | code | erase call | purge |
|---|---|---|---|
| `baseline` | main where the candidate branched (`git merge-base origin/main HEAD`, recorded in `MANIFEST`) | deletes the segment's keys; nothing is compacted | none |
| `candidate` | the async-purge branch plus this record's bench commits (this branch, rebased onto it once it exists) | hides | one pass over all pending segments |

The baseline is a reference for the erase call, the disk and the residue. It certifies a physical
delete while the bytes stay on disk (#317), so no rule depends on beating it, and it has no purge.

The runners (`memory-bench/.../ErasureCost.java` for fixtures, `PurgeCost.java` for pulses) use
only API present on both arms. `run.sh prepare` copies them into a detached worktree at the
baseline commit, builds both arms, refuses if any measured module has uncommitted changes or if
both arms carry the same `memory-core` jar, and records commits and jar hashes in `MANIFEST`.

**The purge entry point is named, not assumed.** The branch that adds it did not exist when this
was written. `PURGE_CALL=<Class>#<method>` names it; `PurgeCost` finds it by reflection on the
`Memory` facade (no argument, or one `Instant`) and refuses to start if the jar lacks it.
`run.sh` refuses every purge tier but `purge-smoke` without `PURGE_CALL`. The completion record the
call returns is stored with each pulse. If the branch exposes the pass differently (a scheduler
only, no callable method), the runner change is made and committed here **before** any data, and
this paragraph is updated in the same commit.

## Store construction (fixtures)

`ErasureCost fixture` builds one store per cell, laid out as the server lays out a data directory
with `memory.server.index=vectors` (`MemoryServerConfig.java:554-561, 754-787`): `memories.log`,
`sessions.log`, `vectors/`.

- **Records:** N records in N/R segments (`MemoryScope.of("bench", "u<seg>")`), written through
  `MemoryStore.remember`, each a semantic memory with `authority=HUMAN`.
- **Text:** unique user turns of LongMemEval-S (`longmemeval-s.json`, sha256
  `d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`, MIT; published, nobody here
  wrote it), in file order, cycled: 93,931 unique turns, mean 248 bytes. Each record carries a
  unique marker `[r<id>]` for the residue scan. The data is not committed.
- **Sessions:** one working-memory session per segment, 10 user turns appended one at a time
  through `Memory.append`; each turn carries a marker `[t<seg>_<turn>]`.
- **Vectors:** synthetic, a Gaussian unit vector seeded by the sha256 of the text, 768 dimensions.
  No model is opened. The collection is built by the server's restart path (`reindexAll()` over
  `VectorCollectionIndex.persistentIn`), in one commit.
- **Not included:** the audit journal (off unless `memory.server.audit.journal` is set,
  `MemoryServerConfig.java:511`), attachments, consolidation tiers.

Each fixture is built once by the baseline jar and copied (`cp -a`, `sync`) before each arm.

## Pulses

`ErasureCost purge` opens a copy of the fixture through the facade as the server composes it,
calls `reindexAll()`, and **refuses to continue if it re-embedded anything**. Then:

1. Ten quiet probe rounds, one second apart (three at `purge-large`). A round is one write
   (`Memory.remember`, through admission), one session append and one recall with `touch=true`
   (the server default, `SearchRequest.java:95-97`), on the kept segments (the first
   max(2, S/10), never erased).
2. Pulses, in a seeded order. A pulse with P pending segments:
   - **hides** P segments, one `Memory.erase` call each, timing every call. One probe round goes
     out 50 ms into each call. Right after each call the runner checks that
     `engine().records(segment)` is empty (`hidden_immediately`);
   - **purges**: it calls the purge entry point once and times it. Probe rounds fire every 200 ms
     until the call returns, and at least once, so a short purge still gets a sample;
   - measures disk bytes before hiding, after hiding and after the purge, and waits 1 s.
3. Ten quiet probe rounds again.
4. Close, then scan every file under the data directory for the purged segments' markers
   (residue) and for the kept segments' markers (`kept_plaintext`).

Background load runs throughout: a memory writer at 0.5 per second, a session writer at 5 per
second and a touching reader at 0.5 per second (at `purge-large`, only the session writer, at 2
per second). Pacing is closed loop. The rates are low because of the disk numbers in "What the
pilots showed". Before each pulse **and before each hide** the runner checks free space and stops,
recording `aborted`, below 20 GB.

JVM: `-Xmx24g -Xms24g` for both arms. Arm order alternates by cell, from the seed.

## Grid

Cells are `<records>x<records per segment>`; pulses are `P:count`.

| tier | cell | candidate pulses | baseline pulses | gate |
|---|---|---|---|---|
| `purge-smoke` | 1000x10 | 1:2, 10:2 | 1:2 | laptop harness check only; no timing claim |
| `purge-small` | 10000x10 | 1:5, 10:5, 100:2 | 1:5 | runs first on the box |
| `purge-mid` | 100000x100 (**decision cell**) | 1:5, 10:5, 100:2 | 1:5 | refuses until `summary-purge-small.json` exists |
| `purge-batch` | 100000x10 | 1000:1 | 1:5 | refuses until `summary-purge-small.json` exists **and** `ALLOW_BATCH=1` |
| `purge-large` | 1000000x100 | 1:2, 10:2 | 1:5 | refuses until `summary-purge-mid.json` exists; re-project hours first |

The baseline has no purge, so batching changes nothing it measures; it runs single pulses only.

**Why `purge-batch` has its own gate.** If the candidate's erase call commits a whole vector
generation, as main's does, then hiding 1,000 segments at 10^5 records writes about 1,000 x 350 MB.
That does not fit on a 240 GB disk, and the free-space guard would stop it. `purge-small` reports
the bytes each hide adds (`disk_after_hide - disk_before_hide`). The owner sets `ALLOW_BATCH=1`
only if that is small, and otherwise records the cost of a hide as a finding against the branch.
The same reason keeps P = 1,000 out of `purge-large`.

## Metrics (implemented only in `summarize_purge.py`)

Percentiles are nearest-rank.

- **Erase call:** latency of every `Memory.erase` call, p50, p95 and max, overall and per P;
  separately for the erase calls issued during a pass (`probe_erase`); and for both together,
  which is what the erase-call threshold reads (amendment 2026-11-09).
- **Purge duration:** each pulse's purge call, p50 and max per P, per cell. Store size is the cell;
  batch size is P.
- **Purge pulse stall:** the latency of every write, session-append and recall probe issued during
  a purge call, p50, p95 and max per P. The decision reads the **worst P's p95**.
- **Erase-call stall:** the same for the probes 50 ms into each erase call.
- **Quiet probes:** p50 and p95 per kind, outside every pulse: the reference, and the ingest and
  recall latencies #328's protocol reuses.
- **Disk:** total bytes before, after each hide, after each purge and at the end; also per file and
  the vector generation count in `run.json`.
- **Residue and kept data:** occurrences of purged and kept markers in every file after close.
- **Completion records:** the purge call's return value, per pulse.

### Validity gates (a cell that fails one is invalid, not a result)

- the candidate's purges all return without error; its residue after the last purge is **zero**,
  and the baseline's is above zero (the effect check that the purge ran and that the jars are what
  they say);
- both arms still hold the kept segments' markers;
- every erase call hid its segment at once (`hidden_immediately` equals the number of hides), in
  both arms;
- no failed erase call, probe or background operation; no `aborted`;
- `open_reembedded == 0`.

## Decision rule (CONFIRMED by the owner, 2026-11-09)

> **Merge the async purge** if, in the decision cell (10^5 records, 1,000 segments), on the
> candidate:
> - the write probe and the session-append probe during the purge each have p95 ≤ **1 s**, for the
>   worst P measured (1, 10 or 100);
> - the erase call has p95 ≤ **1 s**, over erase calls on a quiet store **and** erase calls issued
>   while a purge pass is running (clarified 2026-11-09, see "Amendment 2026-11-09");
>
> and the purge duration has max ≤ **10 min** for 1,000 pending segments at 10^5 records
> (`purge-batch`), and max ≤ **1 h** at 10^6 records (`purge-large`, the largest P run there).
> **Otherwise** it does not merge as is. The report names the limit that failed.

Reasoning:

- **Writer stall ≤ 1 s p95 at 10^5 is the binding term.** It is the bound the research for this
  decision recommends, and the one the inline protocol proposed: the lock is store-wide, so every
  tenant on the node pays it, and a write is usually issued from inside an agent's turn, where a
  pause of about a second starts to show (a common interaction heuristic, not measured here).
  The worst P is used because the purge exists to batch; a pass that meets the bound for one
  pending segment and misses it for a hundred fails. **What this implies, and should be read
  before data:** if the pass holds the write lock for its whole duration, the stall *is* the purge
  duration. So the pass meets the bound either by taking under a second at 10^5 records, or by
  doing its work in slices that release the lock between them. The pilots project a whole-store
  pass at about 2.4 s at 10^5 (`PROJECTION.md`, a projection), which suggests a single-hold pass
  will not meet it.
- **Erase call ≤ 1 s p95.** The call only hides now. It is synchronous, and the subject's request
  should return like any other write. On main the erase call deletes and commits a whole vector
  generation (see below), so the baseline number shows how far a delete-based hide is from this.
- **Purge duration ≤ 10 min for 1,000 pending at 10^5, ≤ 1 h at 10^6.** The design promises
  completion within 24 h, and the pass runs once for everything pending. A pass of at most 1 h at
  the largest size measured leaves more than an order of magnitude for growth in store size,
  pending count, retries and a busy node before the 24 h promise is at risk. 10 min at 10^5 is the
  same margin, one size down. Duration is bounded separately from stall because a sliced pass can
  keep each stall short while taking arbitrarily long.
- The `recall` probe during the purge is reported, not gated: recall with `touch=true` writes, so
  it waits like a write, and the write probe already covers that.

## Amendment 2026-11-09 (before any data): erase calls during a running pass

Recorded and pushed before the first measured run. It clarifies the confirmed erase-call threshold;
it does not add one, and no limit changes.

**Clarification.** The confirmed threshold "erase call p95 ≤ 1 s" holds for erase calls issued
**while a purge pass is running**, not only on a quiet store. A pass that made new erasures wait
for it would move the stall from writers to the subject's own request, which the threshold exists
to bound.

**Measurement added.** During each purge call, alongside the write, session-append and recall
probes, the prober issues one `Memory.erase` on a fresh, never-erased segment per probe round, up
to 5 per pulse (`--erase-probes-per-pulse 5`). Each is timed (kind `probe_erase`, tagged with the
pulse) and checked for being hidden at once. At least one probe round runs per pulse, so every pulse
has at least one erase call during its pass, unless the pass ends first. A pass shorter than one
round can finish before the erase call starts, in which case the call measures a quiet store.
These segments come from the same seeded order as the pulse hides; each cell's
segment budget includes them.

**Evaluation.** `summarize_purge.py` takes the erase-call p95 over the pulse hides and the
during-pass erase calls together (`erase_call_ms.quiet_and_during_purge`), and also reports each
set alone. New validity gates: the candidate made at least one erase call during a pass with no
failure, and every such call hid its segment at once.

**Residue.** Erase calls made during the last pass are still pending when it returns, so the runner
makes one untimed drain call to the purge entry point after the last quiet probes. The residue scan
covers the during-pass segments too. The drain's result is recorded, and a failed drain invalidates
the cell.

`thresholds.json` records the clarification in `erase_call_samples`; its values are unchanged.

## What the pilots showed (byte counts, not timings)

From the inline pilots in `raw/smoke-laptop-draft1/` and `raw/smoke-laptop-inline/`:

- memory opens its vector collection as `FLAT`, the vectors-db 0.1.32 default (`javap -c` on
  `VectorCollectionBuilder.<init>`: `getstatic IndexType.FLAT`, `putfield indexType`). Each
  generation directory holds `idmap.bin`, `manifest.bin`, `metadata.bin` and `vectors.bin`
  (1000 x 768 x 4 = 3,072,000 bytes at 10^3 records) and no graph file;
- every commit writes a whole new generation, and main never deletes one. One draft baseline run of
  1000x10 grew `vectors/` from 3,532,701 bytes in 2 generations to 1,472,638,434 bytes in 304
  (`raw/smoke-laptop-draft1/1000x10/baseline/run.json`, `disk_before`, `disk_after`).

On main, every write, every touching recall and every erase call commits, so each one rewrites the
whole vector collection: about 350 MB at 10^5 records, and 3.5 GB at 10^6. This is why the
background rates are low and the batch tier is gated. It also bears on the purge: deleting the
accumulated generations is part of what a pass reclaims.

**Note 2026-11-10 (background only, before any data; no metric, rule or threshold changes).** The
paragraph above describes main before #339. The baseline for the r5 run is main at `7425ebfe`, which
includes #339 (E129, `../2026-11-09-vector-commit-cadence/`): there a recall that returns records
creates no generation, and the vectors pruner settles old generations (2 settled directories in
every E129 cell). Writes still write one whole `FLAT` generation each (integrallis/vectors#120), and
on main an erase call deletes records and commits, so it is a write in this sense. The
free-space guard and the `purge-batch` gate stay as written: whether a candidate hide writes a whole
generation is still what `purge-small` reports, and the baseline's growth during a run is now
bounded by the pruner rather than by the guard.

## What this run cannot test (no data, not no effect)

- **Real embeddings.** Synthetic vectors carry no structure. With `FLAT`, compaction copies vectors
  and a scan does not depend on their values, so this should not move the numbers; an HNSW
  collection is not measured.
- **A long-lived store.** The fixture's collection starts with two generations. A store that has run
  for weeks on main holds far more, and the first purge on it deletes far more.
- **The 24 h scheduler itself.** The runner calls the pass directly. When the scheduler fires, and
  whether it fires within 24 h of the first pending erasure, is a correctness test, not a timing one.
- **A purge interrupted by a crash**, and whether pending erasures survive a restart.
- **Cold page cache**, remanence below the file layer (#328), the audit journal's redaction, and
  any box type but this one.

## Running it

```bash
WORK=/tmp/erasure-work ./run.sh prepare                    # local, after rebasing onto the purge branch
# box, with the bundle and longmemeval-s.json in /root/erasure-work:
export PURGE_CALL=com.integrallis.memory.facade.Memory#METHOD   # the branch's purge method, read from its code
./run.sh machine
./run.sh fixtures purge-small && ./run.sh runs purge-small && ./run.sh summarize purge-small
./run.sh fixtures purge-mid   && ./run.sh runs purge-mid   && ./run.sh summarize purge-mid
ALLOW_BATCH=1 ./run.sh fixtures purge-batch && ALLOW_BATCH=1 ./run.sh runs purge-batch && ./run.sh summarize purge-batch
./run.sh fixtures purge-large && ./run.sh runs purge-large && ./run.sh summarize purge-large
```

Box operations follow the bench-box routine: a control record before provisioning, a firewall open
only to the operator's address, a `delete-by` label, then delete and re-audit. Raw artifacts land in
`raw/box/`.

## Pilot and projection

`raw/smoke-laptop-async-r5/` holds `purge-smoke` against the candidate the run targets,
`fix/317-erase-async-purge-r5` (#365, head `307048c2`, baseline main at `7425ebfe`), with the
amendment's during-pass erase calls, and
`PURGE_CALL=com.integrallis.memory.facade.Memory#purgePending`: the entry point resolves, every
erase call hid its segment at once, the candidate leaves no residue after the purge and the
baseline does, and each purge returns its certificates. A harness check; its timings are not
results. `raw/smoke-laptop-async-r3/` (#353), `raw/smoke-laptop-async-r2/` (#348),
`raw/smoke-laptop-async/` (#346) and `raw/smoke-laptop-purge/` are earlier pilots of this design. The candidate
branch does not exist yet, so the candidate arm there is #325's inline code with
`PURGE_CALL=com.integrallis.memory.facade.Memory#reindexAll` standing in for the purge. That proves
the reflective call, the pulses and probes, the disk records, the residue scan and the summary. It
does not measure a purge. `PROJECTION.md` (generated by `project.py`) projects box hours from the
pilots, with every assumption printed. No pilot timing is a result.
