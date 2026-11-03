# W2.2 — projection render time at 100, 1,000 and 10,000 entries (#14, feeds #21)

**Question.** How long does `Projection.render` take to write a scope of 100, 1,000 and 10,000
records from published data, cold (empty directory) and warm (unchanged store, so nothing to
write), and how large are the tree and `MEMORY.md`?

**Written before the run.**
- *Expectation:* render time grows linearly with the record count, and a cold render of 10,000
  records takes under 1 s. This is a guess written down so the result can disagree
  with it, not a claim.
- *Decision rule:* none for #14. This is a measurement whose consumer is #21: it decides the
  index policy on token counts, and render time is one column of its table.
- *Kill criterion:* if a cold render of 10,000 records takes more than 10 s, rendering a whole scope
  on demand is not viable and incremental re-render (out of scope for #14) must come before #21.

**Data.** LongMemEval-S, `memory-datasets/cache/longmemeval-s.json`, sha256
`d6f21ea9d60a0d56f34a05b609c79c88a451d2ae03597821ea3d5a9678c3a442`, loaded through the bench's own
`LongMemEvalEvalSet` (one document per turn, `"<role>: <content>"`, the id is
`<session id>#<turn index>`). The first N distinct turn ids in file order become records, so the
three sizes are nested prefixes. One record per turn is a choice the projection does not make for
itself (#67 decides the unit); per-session records would be fewer and longer.

**Store.** `MemoryStore` over `InMemoryDocumentStore` and `BruteForceVectorIndex(1)` (render never
reads vectors), in-memory journal, every record written with `remember` at its turn's timestamp
and `authority` `IMPORT`. LongMemEval-S holds no supersession, so every record is current, every
file is at the root, and `log.md` has one `ADMITTED` line per record. A closed-reading share is not
exercised.

**Timing.** `System.nanoTime` around `Projection.render`, on the local SSD (macOS temp directory).
Per size: 2 warm-up cold renders (discarded), then 5 cold renders, each into a fresh directory,
and 5 warm renders into the last directory. The raw file records every trial, not only a summary.

**Machine.** Reported runs: a Hetzner cpx62 bench box (16 shared vCPU AMD EPYC-Genoa, 30 GB,
Ubuntu 24.04, kernel 6.8.0-138, ext4), OpenJDK 25.0.4.1, `-Xmx8g`; control record
`memory-research/research/w2.2-render-2026-11-02-vps-log.md`. Development runs, kept in `raw/` but
not reported as the result: MacBook Pro, Intel Core i7-9750H, 32 GB, macOS (APFS), OpenJDK 25.0.3.
The protocol as first written named the laptop; the machine was changed to the bench box before the
reported runs, and nothing else in the protocol changed.

**Run.** `./gradlew :memory-bench:projectionRenderSweep --args="<out> <longmemeval-s.json>"` writes
`<out>/render-<N>.json`;
`summarize.py` derives `summary.md` from the raw files.

---

## Result (written after the runs; numbers in `summary.md`, generated from `raw/`)

**Reported: two replicates on the bench box (`raw/vps-cpx62-r1`, `-r2`).** Median of 5 trials:

- cold render: about 11 ms at 100 records, 96–100 ms at 1,000, and 859–889 ms at 10,000
- warm re-render (writes nothing): about 11 ms, 39–40 ms, 372–383 ms
- in-memory half (`renderTree`): about 7 ms, 20 ms, 190–194 ms

**Against the expectation: held.** Cold time grows linearly (about 10× per 10× records), and a cold
render of 10,000 records is under 1 s; the slowest of the ten 10,000 trials took 938 ms.
**Against the kill criterion: held** by a factor of about 11.

**Both machines rendered the same bytes.** The two box replicates and the two final laptop
replicates have identical input and tree digests at every size, across OS, JDK build and file
system, so rendering is deterministic and the timings describe one tree.

**Development runs on the laptop.** The same tree took 3.6–4.7 s cold at 10,000 there (median),
with most of the time in writing 10,005 files; these runs found the two defects below and are kept
as a record, not as the result.

**Two defects this measurement found, both fixed before the reported runs:**

1. *The renderer was quadratic.* `links()` scanned every record for each record's predecessors.
   Run 3 measured the in-memory half at 15 → 52 → 2,902 ms (about 56× for 10× the records). A
   predecessor map built once replaced the scan; run 4 measured 11 → 33 → 337 ms. The #14 fixture
   tests stayed byte-equal across the change.
2. *The bench selected different input on every run.* `EvalSet.Query` copied documents with
   `Map.copyOf`, whose iteration order is salted per JVM. Runs 1–4 rendered a different set of
   LongMemEval-S turns each time; it showed as tree sizes that differed at the same record count.
   `Query` now keeps the dataset's order (`EvalSetQueryOrderTest`, which fails on the old code). The
   same defect affected every bench that writes a query's documents in iteration order:
   `DatasetSweep` stores and `IndexRecallGate` builds its HNSW corpus that way, so earlier runs of
   those carried a per-run ingestion order nobody chose.

**What the data cannot say.** All records are current turns. LongMemEval-S has no supersession,
so `history/` and link rendering are exercised only by the #14 fixture tests, not at scale. Token
counts of `MEMORY.md` are #21's measurement, with the reader's tokenizer. Here it is 1.8 MB and
10,006 lines at 10,000 records.

**Runs kept.** Every run is in `raw/`: reported `vps-cpx62-r1`, `vps-cpx62-r2`; development
`run1`, `run2` (same code), `run3-quadratic-links`, `run4-random-input`, `final-r1`, `final-r2`.
