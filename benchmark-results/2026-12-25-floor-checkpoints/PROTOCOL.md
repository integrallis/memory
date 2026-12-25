# Grouped vector checkpoints for the durable floor

Registered before structural observations. Baseline production source is
`036e123d6a83ddb68eb78e2a3dd335bf2ac64df0`, using released Vectors 0.1.48,
Models 0.5.26 and ModelJars 0.1.84. Freeze the instrument commit before running.

Hypothesis: accumulating locally durable vector writes and folding them at the existing
floor commit boundary reduces generation publications for batched writes while preserving
the floor's published snapshot. This is an explicit opt-in candidate, not a change to the
default. Generic shipped vector-index openers retain their current commit semantics.
No vector-log tail may be implicitly treated as remotely durable: the floor must checkpoint
and wait for that exact generation before publishing its descriptor. Closing the index
before the floor must preserve this guarantee, including failure paths.

Structural workload: a real persistent Memory VectorCollectionIndex and ObjectStoreFloor,
with a counting HeapStorageBackend. Dimension 256; N=1,024 and 4,096; full and incremental
shipping. Seed all N records in one index commit, await shipping, and commit the floor.
Each independent arm then makes 32 ordinary index commits: append fresh IDs, replace IDs
0..31, or delete IDs 0..31. Flush the floor at the batch boundary. A no-op second floor
commit confirms the descriptor names the completed vector snapshot on the baseline too.
Random vectors use java.util.Random(33925000 + 31 * row + revision), 256 nextFloat()-0.5
components; original records use revision zero, mutations revision one. Preserve all rows.

Observe generation-publication count, sum of lengths of files in newly published generation
directories, successful remote PUT bytes and PUT count after the seed. The summed lengths
are **logical generation payload lengths**, not physical filesystem writes: hard-linked
deletion payloads can appear repeatedly. Do not claim latency, IOPS, provider cost or physical
disk-byte savings from these observations. Record no benchmark timing comparison locally.

Before and after a fresh cold restore, all expected IDs, exact normalized vectors and stored
record text must agree; deleted IDs must be absent. Ordered top-10 IDs for the fixed query
(row N+7, revision3) must agree. Score bits are not an acceptance gate: the separately recorded
Vectors SIMD score variability remains outside this experiment. No timing is used as a gate.

Candidate structural gate, frozen now: reduce generation publications and summed logical
payload lengths by at least 90% for every 32-write arm, with no correctness failure. Report
remote PUT bytes/count alongside them; no promised remote-transfer reduction. Baseline and
candidate use this unchanged instrument. A failed attempt is retained, not retried silently.
One attempt per frozen source; maximum ten minutes per arm and twenty minutes per command.
Use existing local hardware, JDK25 and at most two Gradle workers; no provider spend or cloud
provisioning. Preserve source hashes, runtime/hardware, command and raw JUnit observations.

Additional required correctness gates before merge: empty stores, direct and recipe-bound
openers, real-server configuration and cold restore, pending local writes before scheduled
flush, index-before-floor close, blocked/failed shipping without premature floor publication,
local crash/reopen, descriptor-pinned historical reads, concurrent writes/commits/close, and
selective/full erasure with both remote formats. Preserve existing default-mode contracts.

Published-data parity is a separate qualification before making broader retrieval claims:
use the already cached ANN-Benchmarks GloVe-100-angular (SHA256
`544af1d5e84e112cd4749571dcfd8ca109818a572f850af75a3a09e093a953c4`) and
Fashion-MNIST-784-euclidean (`7f24e5122b71346346686a6ea80e08d9145b9c020f9f2db4c4c799dfcfc96a07`).
Seed train rows0..4095, append4096..4127, replace IDs0..31 with4128..4159, then delete64..95.
Use test rows0..63 in order, top-k10, fresh cold roots after each state, both shipping modes.
Compare every stored vector/document and ordered result ID against the ungrouped control.
Memory's unit-vector/cosine contract applies to both fixtures; do not score against their
full-dataset neighbor tables or claim model/reader accuracy. Freeze that instrument before
its run, with a separate 30-minute local ceiling and no automatic retries.

This does not replace the upstream immutable append/replacement format work in Vectors #232
or establish #339's dedicated-host latency goal. Those remain explicit follow-ups.
