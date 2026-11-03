# W2.2 — projection render time at 100, 1,000 and 10,000 entries (#14, feeds #21)

**Question.** How long does `Projection.render` take to write a scope of 100, 1,000 and 10,000
records from published data, cold (empty directory) and warm (unchanged store, so nothing to
write), and how large are the tree and `MEMORY.md`?

**Written before the run.**
- *Expectation:* render time grows linearly with the record count, and a cold render of 10,000
  records takes under 1 s on this laptop. This is a guess written down so the result can disagree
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

**Machine.** MacBook Pro, Intel Core i7-9750H @ 2.60 GHz (6 cores, 12 threads), 32 GB, macOS
(Darwin 25.6.0), OpenJDK 25.0.3, `-Xmx8g`. A laptop with other work running. These are
order-of-magnitude numbers, not a controlled benchmark.

**Run.** `./gradlew :memory-bench:projectionRenderSweep` writes `raw/render-<N>.json`;
`summarize.py` derives `summary.md` from the raw files.

---

## Result (written after the runs; numbers in `summary.md`, generated from `raw/`)

**Against the written expectation: missed.** A cold render of 10,000 records took a median of
3.6 s and 4.7 s in the two final replicates (slowest trial 9.4 s), not under 1 s. Most of it is the
file system: the in-memory half (`renderTree`) is about 0.3 s at 10,000, and the rest is writing
10,005 files, each as a temp file moved into place. A warm re-render, which writes nothing but
reads every file to compare, is about 1 s at 10,000.

**Against the kill criterion: held.** No cold 10,000 render reached 10 s. The slowest, 9.4 s, came
within 0.6 s of it on a machine under load (load average 12–14 on 12 hardware threads during the
final runs), so the margin is thin on this laptop and unknown elsewhere.

**Scaling.** In the final runs, cold renders go from about 50 ms (100 records) to about 400 ms
(1,000) to 3.6–4.7 s (10,000), so roughly linear. The in-memory half also scales linearly
(10 → 28–93 → about 310 ms).

**Two defects this measurement found, both fixed before the final runs:**

1. *The renderer was quadratic.* `links()` scanned every record for each record's predecessors.
   Run 3 measured the in-memory half at 15 → 52 → 2,902 ms (about 56× for 10× the records). A
   predecessor map built once replaced the scan; run 4 measured 11 → 33 → 337 ms. The #14 fixture
   tests stayed byte-equal across the change.
2. *The bench selected different input on every run.* `EvalSet.Query` copied documents with
   `Map.copyOf`, whose iteration order is salted per JVM. Runs 1–4 rendered a different set of
   LongMemEval-S turns each time; it showed as tree sizes that differed at the same record count.
   `Query` now keeps the dataset's order (`EvalSetQueryOrderTest`, which fails on the old code), and
   the two final replicates have identical input and tree digests. The same defect affected every
   bench that writes a query's documents in iteration order: `DatasetSweep` stores and
   `IndexRecallGate` builds its HNSW corpus that way, so earlier runs of those carried a per-run
   ingestion order nobody chose.

**What the data cannot say.** All records are current turns. LongMemEval-S has no supersession,
so `history/` and link rendering are exercised only by the #14 fixture tests, not at scale. Token
counts of `MEMORY.md` are #21's measurement, with the reader's tokenizer. Here it is 1.8 MB and
10,006 lines at 10,000 records.

**Runs kept.** Every run is in `raw/`, including the ones made with the defects: `run1`, `run2`
(same code), `run3-quadratic-links`, `run4-random-input`, `final-r1`, `final-r2`.
