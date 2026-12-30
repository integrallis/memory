# Indexed claim-neighbourhood preparation (#388)

The frozen adoption rule passes: ordered walk parity holds at every population, and the indexed
10,000-record mean is lower in both paired invocation comparisons. See [all observations](table.md).
The change avoids decoding unrelated records when preparing a sparse claim neighbourhood.
It preserves caller readability, stale and temporal filtering, inverse edges and traversal bounds.

This is a component comparison on a standard GitHub Actions macOS runner: virtual Apple M1,
three CPUs, 7 GiB RAM, Temurin 25.0.5.1, fixed 1 GiB heap. It is not dedicated-host server latency,
write throughput, retrieval quality, or a claim of constant-time traversal. Vocabulary matching
still scans the segment vocabulary; dense hubs and broad queries can require substantial work.
The index stores candidate IDs and vocabulary, with current durable records checked on hydration.
Writes, erasure, reindex and lazy startup maintain the index under the existing store lock.

The constructed fixture holds six connected edges fixed while filling with unrelated claims.
Both arms use the same MemoryStore records, caller predicate, seeds, depth and ordered walks.
All four invocations and all three forks per population are retained, including JMH allocation
metrics and intervals. The [protocol](PROTOCOL.md) preceded implementation. The two host amendments
preceded the CI measurement; the idle threshold and adoption rule were unchanged.

Measured source: `f2640424d98e99d67895791db15d688f5303c305`, preserved as
`refs/records/2026-12-30-claim-neighbourhood`. Successful CI run:
https://github.com/integrallis/memory/actions/runs/52725271224.
`raw/publication.json` binds original hashes to published bytes, with home prefixes redacted.
Runtime artifacts, preflights, oracle, JVM flags and all observations are retained in `raw/`.
`python3 summarize.py` verifies hashes, protocol, exact experiment shape, oracle, idle gates and
the raw-iteration means, then regenerates the table and summary byte for byte.

Failed attempts remain in `attempts/`: the initial local timing was interrupted for missing its
idle preflight and excluded without inspecting its values; its original-file hashes are retained.
Three subsequent local attempts and the first CI attempt failed readiness before timing. The
second local attempt's process arguments are withheld; its readiness JSON and private original
remain retained. The successful CI attempt also retains every failed readiness window.

Correctness checks cover old-scan read amplification (genuine failing regression on main),
ordered full-scan parity, stale and historical claims, private bridges, cycles, inverse edges,
dense hubs, metadata replacement, restart and erasure. API/core/security checks, shipped HTTP
graph narration and route-principal tests, packaged graph scenarios, static analysis, reachability
and E2E configuration coverage passed before publication.

This does **not** close #388: secure graph traversal across the authorized union of scopes remains
separate acceptance work. No scope-union behavior or default retrieval policy changes here.
