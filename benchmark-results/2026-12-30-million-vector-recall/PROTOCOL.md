# Million-vector adapter qualification (#60)

Frozen before observing retrieval or timing on the published corpus. This qualifies the actual
Memory adapter at scale; it does not change its FLAT default or claim answer quality.

Use [ANN-Benchmarks](https://github.com/erikbern/ann-benchmarks#data-sets)
`https://ann-benchmarks.com/gist-960-euclidean.hdf5`, 3,844,648,288 bytes, SHA-256
`8e95831936bfdbfa0a56086942e2cf98cd703517c67f985914183eb4cdbf026a`.
Use all 1,000,000 training rows and all 1,000 native query rows, 960 float32 dimensions, in file
order. Export unchanged little-endian float32 values with row/dimension headers and independent
hashes; reject missing, nonfinite, zero-norm, reordered or shortened inputs. The original file
labels Euclidean distance. Memory's adapter and BruteForceVectorIndex implement COSINE: this
experiment measures cosine on the published GIST vectors, NOT the file's Euclidean neighbour
labels. Never reuse those labels as the oracle or describe this as the ANN-Benchmarks Euclidean
leaderboard. The actual production normalization stays inside each Memory index.

Compare BruteForceVectorIndex with VectorCollectionIndex wrapping an explicitly HNSW collection:
M=16, efConstruction=200, one build thread, NONE quantizer, COSINE. Use the existing
RecallIndexConfiguration and retain actual collection/search configuration. Memory's adapter
controls its initial search-list size and may widen it at tied boundaries; report this policy
and effective defaults rather than claiming a fixed efSearch override. No tuning after outcomes.
The predeclared result may be failure to reach 0.99, as the issue expressly permits. Also report
whether the later phase goal of 0.995 is met; do not silently substitute one threshold for another.

Exercise the production `upsert`, `commit`, and `search` methods with one namespace/partition,
ordinary semantic records, no restrictive filters, and no deletes. Build every index from all
rows. Record construction/commit time separately from search and verify the final index size.
Use identical stable IDs and tie-breaking. Every query runs at k=10 and k=40. Retain all ordered
IDs/scores and per-query search nanoseconds, never just an aggregate. The brute result for each
native query/k is the exact oracle; report mean recall, worst-query recall, perfect-query rate,
and p50/p95 search milliseconds. Report JVM heap samples, process peak RSS and build cost.
These are observed component latencies on the named host, not server latencies or an SLA.

Run fresh JVM forks in brute/HNSW/HNSW/brute order, JDK25, 12GiB maximum heap, identical JVM
flags, one query at a time. Each fork warms up on the first 20 native queries at both cutoffs,
then measures all 1,000 in original order. Warm-up rows remain in the full measured population.
Keep the two observations separate and report both; deterministic IDs from brute forks must
match. Report any HNSW repeat differences. No timing-based exclusion of slow queries/forks.

Use one standard GitHub-hosted Ubuntu runner, with a four-hour workflow ceiling; no larger paid
runner, external model call or new VPS. Capture actual hardware, OS, JVM args, source SHA,
runtime JAR hashes, commands and UTC boundaries. Before timing, require the last three two-second
CPU samples to be at least 90% idle, no competing build/model process, and free disk at least twice
the retained vector workspace. Compile and run small synthetic correctness/negative controls
before stopping build daemons and taking preflight. Synthetic controls establish instrument
behavior only. The runner may remove its own downloaded HDF5 after export/hash verification to
avoid keeping duplicate arrays; never delete the operator's dataset or cache.

Failures (preflight, memory, deadline, incomplete output, oracle mismatch) remain in the record
with their logs and status. An incomplete million-vector run is not a scale qualification. Do not
retry a failed outcome automatically or lower counts/dimensions to manufacture a passing record.
Commit instrument/protocol before the published run; preserve that exact source ref. Publish
IDs, hashes, timings and configuration, not vector arrays. Independently reconcile full query/
cutoff/fork coverage, IDs, scores, configuration and file hashes. Regenerate summaries byte-for-byte.
