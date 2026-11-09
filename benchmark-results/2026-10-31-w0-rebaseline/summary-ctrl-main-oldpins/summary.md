# ctrl-main-oldpins (655462a, old pins) — Conflict_Resolution, 1 of 1 requested replicates

| replicate | box | jar | commit | prompt | reader | SubEM | F1 | s0 | s1 | s2 | s3 | s4 | s5 | s6 | s7 |
|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|---|
| ctrl-main-oldpins | cpx62 | d96e067a1694 | main 655462a with the old pins (modeljar | production-example | gpt-4o-mini | 64.62 | 34.38 | 63 | 52 | 48 | 42 | 81 | 75 | 82 | 74 |
| **mean (n=1 of 1)** | | | | | | **64.62** | 34.38 | 63.0 | 52.0 | 48.0 | 42.0 | 81.0 | 75.0 | 82.0 | 74.0 |

cost and latency (means over ok replicates): reader tokens in n/a, search ms p50 n/a / p95 n/a, hosted calls n/a, ingest wall s n/a, store rejections n/a

SubEM mean 64.62, no interval at n=1; F1 mean 34.38.

Arm definition versus recorded run configuration (warnings):
- ctrl-main-oldpins: model arm='gpt-4o-mini-2024-07-18' run='gpt-4o-mini'
- ctrl-main-oldpins: require arm=['facts=true', 'factsModel=gpt-4o-mini-2024-07-18', 'graphHops=3', 'supersede=true'] run=['facts=true', 'graphHops=3', 'supersede=true']

Columns are the harness's sample order (or the benchmark's question types for a judged arm); every number is read from the results files named in summary.json.
