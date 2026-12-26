# Grouped vector checkpoints (#339)

The opt-in candidate groups ordinary vector commits at the durable floor's existing commit
boundary. The [pre-run protocol](PROTOCOL.md) fixed the workloads and acceptance gates before
observations. [Regenerated results](RESULTS.md) retain all twelve structural arms and both
published-vector fixtures. No default changed and no new cloud resources were used.

Baseline production is `036e123d6a83ddb68eb78e2a3dd335bf2ac64df0`; its frozen instrument is
`ed4b020e634b30be5a164034ca9452f124b6f0aa`. Candidate production and published instrument are
`ae902118437ef98f4f8da3585b124d8aae28b75c`. The structural instrument's SHA-256 is unchanged:
`5a381feebf0b843c20cf123049df47d2fc718f7206456efd5588b08a81ecda0b`. Each measurement ran once.

Runtime: Temurin 25.0.3+9-LTS on macOS 26.6.2, Intel i7-9750H, six physical/twelve logical cores,
32 GiB RAM. Vectors 0.1.48, Models 0.5.26 and ModelJars 0.1.84 were resolved as released
artifacts. Full provenance and the metadata-capture correction are in `raw/environment.json`.
The initial metadata-copy command named an incorrect baseline path; it was corrected during
the candidate run. Production and instrument were already frozen and unchanged.

## Observations and limits

Every 32-write structural arm produced one generation instead of 32. Summed generation payload
lengths fell by at least 96.8%, meeting the frozen 90% gate in every arm. These are logical
file lengths, not physical disk bytes: deletion payloads can be hard-linked. Remote PUT bytes
and counts are also retained. No latency, IOPS or storage-provider price conclusion follows.

Published parity uses the pinned GloVe-100 and Fashion-MNIST-784 subsets, each with seed,
append, replacement and deletion states, both shipping formats, and a fresh cold restore after
each state. All stored IDs, exact normalized vectors, and record text match the expected rows.
All 64 queries per state return the same ordered top-10 IDs for control, grouped writer and
both cold restores. Score bits remain in the raw ranking file as diagnostics; exact score-bit
equality was not an acceptance gate. These subsets use Memory's cosine contract, including
Fashion-MNIST; they do not use the full-corpus published neighbor tables as ground truth.

The baseline server scenario failed because the grouped setting/config field did not exist.
An initial scenario setup omitted the explicit embedder setting; that setup error was corrected
before freezing the instrument. Both initial scenario attempts are retained in the local audit
archive. Regression tests exposed per-write generations, interrupted-upload recovery and WAL
replay on disabling grouping before the corresponding fixes. The fixed candidate passed
20 focused checkpoint cases, four SeaweedFS restore combinations, three HTTP erasure cases,
and the real-server scenario with two local-data wipes. The opt-in live-provider test was not run.

The post-measurement audit retained the public default openers and restricted surviving-WAL
recovery to Memory-managed or shipped indexes. A regression first demonstrated that wrapping a
caller-supplied collection otherwise adopted that WAL unexpectedly. The final audit suite also
covers failed reopen and final-shutdown publication in both shipping formats. These compatibility
and failure-path checks do not change the frozen grouped measurement paths or their recorded source.

This is a batching option. It does not implement an immutable local append/replacement format
in Vectors #232 or establish the remaining object-store latency acceptance for Memory #339.
Those issues remain open.

## Reproduction

Run from a fresh checkout with JDK 25. Preserve prior outputs and use a new directory per attempt.

```sh
./gradlew :memory-store-vectors:test --tests '*FloorCheckpointMeasurementTest' \
  -Pcheckpoint.measure=true -Pcheckpoint.grouped=true -PreleasedArtifactsOnly=true \
  --max-workers=2 --console=plain
./gradlew -I benchmark-results/2026-12-25-floor-checkpoints/published.init.gradle \
  :memory-store-vectors:checkpointParity -PcheckpointData=<cached-ann-benchmarks> \
  -PcheckpointOutput=<fresh-output> -PreleasedArtifactsOnly=true --max-workers=2 --console=plain
python3 benchmark-results/2026-12-25-floor-checkpoints/summarize.py
```

The structural baseline uses the frozen instrument commit and `-Pcheckpoint.grouped=false`.
The published instrument verifies both input-file hashes before reading the registered rows.
The independent summarizer refuses missing/duplicate arms or rankings and regenerates
`RESULTS.md` and `summary.json` byte for byte from retained raw observations.
